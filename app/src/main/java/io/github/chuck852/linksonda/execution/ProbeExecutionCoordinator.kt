package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ResultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@OptIn(ExperimentalCoroutinesApi::class)
class ProbeExecutionCoordinator(
    private val gateway: ProbeExecutionGateway,
    private val results: ResultRepository,
    private val history: ProbeHistoryRepository,
    private val network: NetworkSnapshotProvider,
    private val scope: CoroutineScope,
) {
    private data class Progress(
        val running: Set<ProbeKey> = emptySet(),
        val errors: Map<ProbeKey, String> = emptyMap(),
    )

    private val progress = MutableStateFlow(Progress())
    private val jobsLock = Any()
    private val jobs = mutableMapOf<ProbeKey, Job>()
    private val activeProfiles = mutableSetOf<ProfileId>()

    val state: StateFlow<ProbeExecutionState> =
        combine(network.current, progress) { snapshot, current ->
            ProbeExecutionState(
                currentNetwork = snapshot,
                running = current.running,
                errors = current.errors,
            )
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = ProbeExecutionState(network.current.value, emptySet(), emptyMap()),
        )

    fun run(profile: MonitoringProfile, mode: ProbeMode) {
        val keys = profile.preset.probes.map { it.key }
        val started = synchronized(jobsLock) { activeProfiles.add(profile.id) }
        if (!started) {
            rejectBusy(keys)
            return
        }
        val semaphore = Semaphore(profile.schedule.maxConcurrentProbes)
        scope.launch {
            try {
                val capture = captureOrRecord(keys) as? CaptureResult.Captured ?: return@launch
                profile.preset.probes.mapNotNull { config ->
                    start(config, mode, semaphore, capture.snapshot, joinExisting = true)
                }.joinAll()
            } finally {
                clearBusy(keys)
                synchronized(jobsLock) { activeProfiles.remove(profile.id) }
            }
        }
    }

    fun retry(config: ProbeConfig, mode: ProbeMode) {
        scope.launch {
            if (synchronized(jobsLock) { jobs[config.key] } != null) {
                rejectBusy(setOf(config.key))
                return@launch
            }
            val capture = captureOrRecord(setOf(config.key)) as? CaptureResult.Captured ?: return@launch
            start(config, mode, semaphore = null, captured = capture.snapshot, joinExisting = false)?.join()
        }
    }

    private fun rejectBusy(keys: Collection<ProbeKey>) {
        progress.update { current ->
            current.copy(errors = current.errors + keys.associateWith { BUSY_ERROR })
        }
    }

    private fun clearBusy(keys: Collection<ProbeKey>) {
        progress.update { current ->
            current.copy(errors = current.errors.filterNot { (key, message) ->
                key in keys && message == BUSY_ERROR
            })
        }
    }

    fun cancel(key: ProbeKey) {
        synchronized(jobsLock) { jobs[key] }?.cancel()
    }

    private sealed interface CaptureResult {
        data class Captured(val snapshot: NetworkSnapshot?) : CaptureResult
        data object Failed : CaptureResult
    }

    private suspend fun captureOrRecord(keys: Collection<ProbeKey>): CaptureResult =
        try {
            CaptureResult.Captured(network.capture())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            val message = error.displayMessage()
            progress.update { current ->
                current.copy(errors = current.errors + keys.associateWith { message })
            }
            CaptureResult.Failed
        }

    suspend fun test(config: ProbeConfig): ProbeExecutionOutcome {
        val captured = network.capture()
        return bind(gateway.execute(config, ProbeMode.MANUAL), captured)
    }

    fun observeState(keys: Set<ProbeKey>): Flow<Map<ProbeKey, ProbeHistoryState>> =
        network.current.flatMapLatest { snapshot ->
            history.observeState(keys, snapshot?.id, includeNetworkless = true)
        }

    fun observeRecent(key: ProbeKey, limit: Int): Flow<List<ProbeResult>> =
        network.current.flatMapLatest { snapshot ->
            history.observeRecent(key, snapshot?.id, includeNetworkless = true, limit = limit)
        }

    private fun start(
        config: ProbeConfig,
        mode: ProbeMode,
        semaphore: Semaphore?,
        captured: NetworkSnapshot?,
        joinExisting: Boolean,
    ): Job? {
        val key = config.key
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (semaphore == null) {
                    execute(config, mode, captured)
                } else {
                    semaphore.withPermit { execute(config, mode, captured) }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                progress.update { it.copy(errors = it.errors + (key to error.displayMessage())) }
            } finally {
                finish(key, currentCoroutineContext()[Job])
            }
        }
        val existing = synchronized(jobsLock) {
            val current = jobs[key]
            if (current != null) {
                if (!joinExisting) {
                    progress.update { it.copy(errors = it.errors + (key to BUSY_ERROR)) }
                }
                current
            } else {
                jobs[key] = job
                progress.update { it.copy(running = it.running + key, errors = it.errors - key) }
                null
            }
        }
        if (existing != null) {
            job.cancel()
            return if (joinExisting) existing else null
        }
        job.invokeOnCompletion { finish(key, job) }
        job.start()
        return job
    }

    private fun finish(key: ProbeKey, job: Job?) {
        if (job == null) return
        val removed = synchronized(jobsLock) {
            if (jobs[key] === job) {
                jobs.remove(key)
                progress.update { it.copy(running = it.running - key) }
                true
            } else {
                false
            }
        }
        if (removed) clearBusy(setOf(key))
    }

    private suspend fun execute(config: ProbeConfig, mode: ProbeMode, captured: NetworkSnapshot?) {
        val outcome = bind(gateway.execute(config, mode), captured)
        currentCoroutineContext().ensureActive()
        results.saveResult(outcome.result, outcome.network)
    }

    /**
     * The gateway has no snapshot parameter, so bind an outcome to the snapshot captured before
     * execution when both describe the same network. Networkless skips and outcomes for another
     * network keep their own snapshot.
     */
    private fun bind(outcome: ProbeExecutionOutcome, captured: NetworkSnapshot?): ProbeExecutionOutcome =
        if (captured != null && outcome.result.context.networkId == captured.id) {
            ProbeExecutionOutcome(outcome.result, captured)
        } else {
            outcome
        }

    private fun Throwable.displayMessage(): String =
        message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

    companion object {
        const val BUSY_ERROR = "Another manual run is in progress"
    }
}
