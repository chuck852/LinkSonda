package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.DiagnosticSession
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
import io.github.chuck852.linksonda.network.AdmissionSeries
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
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
    private val openDiagnosticSession: ((MonitoringProfile) -> DiagnosticSession?)? = null,
    private val executeDiagnostic: (suspend (ProfileId, ProbeConfig, ProbeMode, DiagnosticSession?) -> ProbeResult?)? = null,
) {
    private class CancellationRequest {
        @Volatile var requested = false

        fun ensureActive() {
            if (requested) throw CancellationException("Probe operation cancelled")
        }
    }

    private data class OwnedRun(
        val profileId: ProfileId,
        val mode: ProbeMode,
        val job: Job,
        val cancellation: CancellationRequest,
    )

    private data class Progress(
        val running: Map<ProbeKey, OwnedRun> = emptyMap(),
        val errors: Map<ProbeKey, String> = emptyMap(),
    )

    private val progress = MutableStateFlow(Progress())
    private val jobsLock = Any()
    private val activeProfiles = mutableMapOf<ProfileId, OwnedRun>()
    private val executionSlots = Semaphore(MAX_CONCURRENT_OPERATIONS)

    val state: StateFlow<ProbeExecutionState> =
        combine(network.current, progress) { snapshot, current ->
            ProbeExecutionState(
                currentNetwork = snapshot,
                running = current.running.keys,
                errors = current.errors,
                manualRunning = current.running.filterValues { it.mode == ProbeMode.MANUAL }
                    .mapValues { (_, run) -> run.profileId },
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
        val semaphore = Semaphore(profile.schedule.maxConcurrentProbes)
        val cancellation = CancellationRequest()
        val series = AdmissionSeries(
            if (mode == ProbeMode.MANUAL) AdmissionSeriesKind.MANUAL_RUN else AdmissionSeriesKind.PERIODIC,
        )
        val batch = scope.launch(series, start = CoroutineStart.LAZY) {
            val diagnostic = openDiagnosticSession?.invoke(profile)
            checks.mapNotNull { config ->
                start(this, profile.id, config, mode, semaphore, joinExisting = true, batchCancellation = cancellation, diagnostic = diagnostic)
            }.joinAll()
        }
        val registered = synchronized(jobsLock) {
            val existing = activeProfiles.putIfAbsent(profile.id, OwnedRun(profile.id, mode, batch, cancellation))
            if (existing != null) rejectBusy(keys)
            existing == null
        }
        if (!registered) {
            batch.cancel()
            return
        }
        batch.invokeOnCompletion {
            synchronized(jobsLock) {
                if (activeProfiles[profile.id]?.job === batch) {
                    clearBusy(keys)
                    activeProfiles.remove(profile.id)
                }
            }
        }
        batch.start()
    }

    fun retry(profileId: ProfileId, config: ProbeConfig, mode: ProbeMode) {
        start(scope, profileId, config, mode, semaphore = null, joinExisting = false)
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
        val run = synchronized(jobsLock) {
            progress.value.running[key]?.also { it.cancellation.requested = true }
        }
        run?.job?.cancel()
    }

    fun cancelManual(profileId: ProfileId) {
        val manual = synchronized(jobsLock) {
            val batch = activeProfiles[profileId]?.takeIf { it.mode == ProbeMode.MANUAL }
            val probes = progress.value.running.values.filter {
                it.profileId == profileId && it.mode == ProbeMode.MANUAL
            }
            // Mark every owner before cancelling any Job. A permit released by the first
            // cancelled job can resume another member before cancellation reaches that child.
            (listOfNotNull(batch) + probes).onEach { it.cancellation.requested = true }
        }
        manual.forEach { it.job.cancel() }
    }

    /** Registers a snapshot step without reading the mutable profile after the run starts. */
    internal suspend fun runCompositeStep(
        profileId: ProfileId,
        config: ProbeConfig,
        execute: suspend () -> ProbeResult,
    ): ProbeResult? = coroutineScope {
        val owner = checkNotNull(currentCoroutineContext()[Job])
        val key = config.key
        val cancellation = CancellationRequest()
        if (register(key, OwnedRun(profileId, ProbeMode.MANUAL, owner, cancellation)) != null) {
            return@coroutineScope null
        }
        try {
            executionSlots.withPermit {
                currentCoroutineContext().ensureActive()
                cancellation.ensureActive()
                execute()
            }
        } finally {
            finish(key, owner)
        }
    }

    /** The operation is a child of the worker. Its own cancellation leaves that worker available. */
    internal suspend fun runBackground(profileId: ProfileId, config: ProbeConfig, sessionId: String): ProbeResult? =
        runBackground(profileId, config, sessionId, null)

    internal suspend fun runBackground(
        profileId: ProfileId,
        config: ProbeConfig,
        sessionId: String,
        diagnostic: DiagnosticSession?,
    ): ProbeResult? = try {
        coroutineScope {
            val owner = checkNotNull(currentCoroutineContext()[Job])
            val key = config.key
            val cancellation = CancellationRequest()
            if (register(key, OwnedRun(profileId, ProbeMode.BACKGROUND, owner, cancellation)) != null) {
                return@coroutineScope null
            }
            try {
                if (!executionSlots.tryAcquire()) return@coroutineScope null
                try {
                    currentCoroutineContext().ensureActive()
                    cancellation.ensureActive()
                    execute(profileId, config, ProbeMode.BACKGROUND, sessionId, diagnostic)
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
    } catch (_: CancellationException) {
        // The child scope has already joined its work. A cancelled worker still propagates
        // parent cancellation so Pause and Stop wait for the entire cycle to unwind.
        currentCoroutineContext().ensureActive()
        null
    }

    suspend fun test(profileId: ProfileId?, config: ProbeConfig): ProbeExecutionOutcome? =
        withContext(Dispatchers.IO) {
            executionSlots.withPermit {
                if (profileId != null && probeEnabled(profileId, config.id) == false) {
                    return@withPermit null
                }
                gateway.execute(config, ProbeMode.MANUAL)
            }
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
        ownerScope: CoroutineScope,
        profileId: ProfileId,
        config: ProbeConfig,
        mode: ProbeMode,
        semaphore: Semaphore?,
        joinExisting: Boolean,
        batchCancellation: CancellationRequest? = null,
        diagnostic: DiagnosticSession? = null,
    ): Job? {
        if (batchCancellation?.requested == true) return null
        val key = config.key
        val cancellation = CancellationRequest()
        suspend fun executeWithSlot() {
            executionSlots.withPermit {
                currentCoroutineContext().ensureActive()
                cancellation.ensureActive()
                batchCancellation?.ensureActive()
                execute(profileId, config, mode, diagnostic = diagnostic)
            }
        }
        val job = ownerScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (semaphore == null) {
                    executeWithSlot()
                } else {
                    semaphore.withPermit { executeWithSlot() }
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
        val existing = register(key, OwnedRun(profileId, mode, job, cancellation), reportBusy = !joinExisting)
        if (existing != null) {
            job.cancel()
            return existing.job.takeIf { joinExisting && existing.profileId == profileId && existing.mode == mode }
        }
        job.invokeOnCompletion { finish(key, job) }
        job.start()
        return job
    }

    private fun register(key: ProbeKey, run: OwnedRun, reportBusy: Boolean = false): OwnedRun? =
        synchronized(jobsLock) {
            val existing = progress.value.running[key]
            if (existing == null) {
                progress.update { it.copy(running = it.running + (key to run), errors = it.errors - key) }
            } else if (reportBusy) {
                rejectBusy(listOf(key))
            }
            existing
        }

    private fun finish(key: ProbeKey, job: Job?) {
        if (job == null) return
        synchronized(jobsLock) {
            if (progress.value.running[key]?.job === job) {
                progress.update { current ->
                    current.copy(
                        running = current.running - key,
                        errors = if (current.errors[key] == BUSY_ERROR) current.errors - key else current.errors,
                    )
                }
            }
        }
    }

    private suspend fun execute(
        profileId: ProfileId,
        config: ProbeConfig,
        mode: ProbeMode,
        expectedSessionId: String? = null,
        diagnostic: DiagnosticSession? = null,
    ): ProbeResult? {
        // This persisted check is the start boundary. Waiting jobs can be disabled while they
        // queue for a permit. After passing the boundary a run may finish and keep its result.
        if (executeDiagnostic != null) return executeDiagnostic.invoke(profileId, config, mode, diagnostic)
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
