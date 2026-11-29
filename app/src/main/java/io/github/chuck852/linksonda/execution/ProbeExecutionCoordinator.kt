package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ResultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class ProbeExecutionCoordinator(
    private val gateway: ProbeExecutionGateway,
    private val results: ResultRepository,
    private val history: ProbeHistoryRepository,
    private val network: NetworkSnapshotProvider,
    private val scope: CoroutineScope,
    private val probeEnabled: suspend (ProfileId, ProbeId) -> Boolean?,
    private val executeStored: (suspend (ProfileId, ProbeConfig, ProbeMode, String?) -> ProbeResult?)? = null,
) {
    private data class Progress(
        val running: Set<ProbeKey> = emptySet(),
        val errors: Map<ProbeKey, String> = emptyMap(),
    )

    private val progress = MutableStateFlow(Progress())
    private val jobsLock = Any()
    private val jobs = mutableMapOf<ProbeKey, Job>()
    private val activeProfiles = mutableSetOf<ProfileId>()
    private val executionSlots = Semaphore(MAX_CONCURRENT_OPERATIONS)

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
        val checks = profile.preset.probes.filterNot { it.id in profile.disabledProbeIds }
        if (checks.isEmpty()) return
        val keys = checks.map { it.key }
        val started = synchronized(jobsLock) { activeProfiles.add(profile.id) }
        if (!started) {
            rejectBusy(keys)
            return
        }
        val semaphore = Semaphore(profile.schedule.maxConcurrentProbes)
        scope.launch {
            try {
                checks.mapNotNull { config ->
                    start(profile.id, config, mode, semaphore, joinExisting = true)
                }.joinAll()
            } finally {
                clearBusy(keys)
                synchronized(jobsLock) { activeProfiles.remove(profile.id) }
            }
        }
    }

    fun retry(profileId: ProfileId, config: ProbeConfig, mode: ProbeMode) {
        scope.launch {
            if (synchronized(jobsLock) { jobs[config.key] } != null) {
                rejectBusy(setOf(config.key))
                return@launch
            }
            start(profileId, config, mode, semaphore = null, joinExisting = false)?.join()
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

    /** A scheduler child owns this job. Stop cancels its children and leaves manual jobs alone. */
    internal suspend fun runBackground(profileId: ProfileId, config: ProbeConfig, sessionId: String): ProbeResult? =
        coroutineScope {
            val owner = checkNotNull(currentCoroutineContext()[Job])
            val key = config.key
            val registered = synchronized(jobsLock) {
                if (jobs.containsKey(key)) {
                    false
                } else {
                    jobs[key] = owner
                    progress.update { it.copy(running = it.running + key, errors = it.errors - key) }
                    true
                }
            }
            if (!registered) return@coroutineScope null
            try {
                if (!executionSlots.tryAcquire()) return@coroutineScope null
                try {
                    execute(profileId, config, ProbeMode.BACKGROUND, sessionId)
                } finally {
                    executionSlots.release()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                progress.update { it.copy(errors = it.errors + (key to error.displayMessage())) }
                null
            } finally {
                finish(key, owner)
            }
        }

    suspend fun test(profileId: ProfileId?, config: ProbeConfig): ProbeExecutionOutcome? =
        withContext(Dispatchers.IO) {
            if (profileId != null && probeEnabled(profileId, config.id) == false) {
                return@withContext null
            }
            executionSlots.withPermit { gateway.execute(config, ProbeMode.MANUAL) }
        }

    fun observeState(keys: Set<ProbeKey>): Flow<Map<ProbeKey, ProbeHistoryState>> =
        network.current
            .map { it?.id }
            .distinctUntilChanged()
            .flatMapLatest { networkId ->
                history.observeState(keys, networkId, includeNetworkless = true)
            }

    fun observeRecent(key: ProbeKey, limit: Int): Flow<List<ProbeResult>> =
        network.current
            .map { it?.id }
            .distinctUntilChanged()
            .flatMapLatest { networkId ->
                history.observeRecent(key, networkId, includeNetworkless = true, limit = limit)
            }

    private fun start(
        profileId: ProfileId,
        config: ProbeConfig,
        mode: ProbeMode,
        semaphore: Semaphore?,
        joinExisting: Boolean,
    ): Job? {
        val key = config.key
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (semaphore == null) {
                    executionSlots.withPermit { execute(profileId, config, mode) }
                } else {
                    semaphore.withPermit {
                        executionSlots.withPermit { execute(profileId, config, mode) }
                    }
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

    private suspend fun execute(
        profileId: ProfileId,
        config: ProbeConfig,
        mode: ProbeMode,
        expectedSessionId: String? = null,
    ): ProbeResult? {
        // This persisted check is the start boundary. Waiting jobs can be disabled while they
        // queue for a permit. After passing the boundary a run may finish and keep its result.
        if (executeStored != null) return executeStored.invoke(profileId, config, mode, expectedSessionId)
        if (expectedSessionId != null) return null
        if (probeEnabled(profileId, config.id) != true) return null
        val outcome = gateway.execute(config, mode)
        currentCoroutineContext().ensureActive()
        results.saveResult(outcome.result, outcome.network)
        return outcome.result
    }

    private fun Throwable.displayMessage(): String =
        message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

    companion object {
        const val BUSY_ERROR = "Another manual run is in progress"
        private const val MAX_CONCURRENT_OPERATIONS = 4
    }
}
