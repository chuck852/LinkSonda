package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeRunStore
import io.github.chuck852.linksonda.domain.CompositeServiceDependency
import io.github.chuck852.linksonda.domain.CompositeUnmeasured
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.network.AdmissionSeries
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
import io.github.chuck852.linksonda.network.AdmissionStepBudget
import java.time.Clock
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Runs one immutable plan; the injected gateway supplies Android or future remote facts. */
class CompositeRunExecutor(
    private val scope: CoroutineScope,
    private val store: CompositeRunStore,
    private val openSession: (MonitoringProfile) -> DiagnosticSession,
    private val executeProbe: suspend (ProfileId, ProbeConfig, DiagnosticSession) -> ProbeResult?,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val lock = Any()
    private var activeJob: Job? = null
    private val current = MutableStateFlow<CompositeRunRecord?>(null)
    private val logger = Logger.getLogger(CompositeRunExecutor::class.java.name)

    val active: StateFlow<CompositeRunRecord?> = current.asStateFlow()

    fun start(
        profile: MonitoringProfile,
        mode: CompositeRunMode = CompositeRunMode.BASIC,
        services: List<CompositeServiceDependency> = emptyList(),
        missingGroups: List<String> = emptyList(),
    ): Boolean {
        val job = synchronized(lock) {
            if (activeJob != null || !scope.isActive) return false
            val snapshot = profile.snapshot()
            val prepared = prepareCompositeRun(snapshot, mode, services, missingGroups)
            scope.launch(start = CoroutineStart.LAZY) { run(snapshot, prepared) }.also { activeJob = it }
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (activeJob === job) activeJob = null
            }
        }
        return job.start()
    }

    fun cancel() {
        val job = synchronized(lock) { activeJob }
        job?.cancel()
    }

    private suspend fun run(profile: MonitoringProfile, prepared: PreparedCompositeRun) {
        val session = try {
            openSession(profile).also { check(it.profileId == profile.id) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            logger.log(Level.WARNING, "Unable to open a composite measurement session", failed)
            return
        }
        val initial = CompositeRunRecord(
            session = session,
            plan = prepared.plan,
            state = CompositeRunState.RUNNING,
            unmeasured = prepared.unmeasured,
        )
        val omissions = initial.unmeasured.associateTo(linkedMapOf()) { it.key to it.reason }
        val completed = mutableSetOf<ProbeKey>()
        val series = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)
        var terminal = CompositeRunState.INTERRUPTED
        var remainingReason = CompositeOmission.ERROR
        var planFinished = false
        current.value = initial
        try {
            store.save(initial)
            // Let each runner reach its own configured timeout. The series deadline also
            // bounds shared-slot waiting and bookkeeping outside those runner timeouts.
            val window = series.remaining().inWholeMilliseconds
            val result = withTimeoutOrNull(window) {
                withContext(series) {
                    executeComponents(profile.id, session, prepared, omissions, completed)
                }
            }
            terminal = result ?: CompositeRunState.COMPLETED
            planFinished = result == CompositeRunState.COMPLETED
            remainingReason = when (terminal) {
                CompositeRunState.NETWORK_CHANGED -> CompositeOmission.NETWORK_CHANGED
                CompositeRunState.INTERRUPTED -> CompositeOmission.EXECUTOR_LOST
                else -> CompositeOmission.PLAN_LIMIT
            }
        } catch (cancelled: CancellationException) {
            terminal = CompositeRunState.CANCELLED
            remainingReason = CompositeOmission.CANCELLED
            throw cancelled
        } catch (failed: Exception) {
            logger.log(Level.WARNING, "Composite measurement interrupted", failed)
        } finally {
            prepared.steps.forEach { step ->
                if (step.config.key !in completed) omissions.putIfAbsent(step.config.key, remainingReason)
            }
            prepared.refinement?.step?.config?.key?.let { key ->
                if (!planFinished && key !in completed) omissions[key] = remainingReason
            }
            val final = initial.copy(
                state = terminal,
                finishedAt = maxOf(clock.instant(), session.startedAt),
                unmeasured = omissions.map { (key, reason) -> CompositeUnmeasured(key, reason) },
            )
            withContext(NonCancellable) {
                try {
                    store.save(final)
                } catch (failed: Exception) {
                    logger.log(Level.WARNING, "Unable to save the composite measurement summary", failed)
                } finally {
                    current.value = final
                }
            }
        }
    }

    private suspend fun executeComponents(
        profileId: ProfileId,
        session: DiagnosticSession,
        prepared: PreparedCompositeRun,
        omissions: MutableMap<ProbeKey, CompositeOmission>,
        completed: MutableSet<ProbeKey>,
    ): CompositeRunState {
        var refine = false
        val refinement = prepared.refinement
        for (step in prepared.steps) {
            val result = executeStep(profileId, session, step, completed, omissions)
            result?.interruptedRunState()?.let { return it }
            if (step.config.key == refinement?.trigger && result?.observedSystemDnsFailure() == true) refine = true
        }
        if (refinement != null && refine) {
            val result = executeStep(profileId, session, refinement.step, completed, omissions)
            result?.interruptedRunState()?.let { return it }
        }
        return CompositeRunState.COMPLETED
    }

    private suspend fun executeStep(
        profileId: ProfileId,
        session: DiagnosticSession,
        step: PlannedComponent,
        completed: MutableSet<ProbeKey>,
        omissions: MutableMap<ProbeKey, CompositeOmission>,
    ): ProbeResult? {
        val key = step.config.key
        currentCoroutineContext().ensureActive()
        omissions.remove(key)
        val result = try {
            withContext(AdmissionStepBudget(step.cost.attempts, step.cost.payloadBytes)) {
                executeProbe(profileId, step.config, session)
            }?.also { check(it.context.probe == key && it.diagnosticSession == session) }
                .also { if (it == null) omissions[key] = CompositeOmission.BUSY }
        } catch (cancelled: CancellationException) {
            // A check-level Cancel releases that owner. Cancel of the whole run propagates
            // after the gateway's non-cancellable partial-facts transaction.
            currentCoroutineContext().ensureActive()
            omissions[key] = CompositeOmission.CANCELLED
            null
        } catch (failed: Exception) {
            omissions[key] = CompositeOmission.ERROR
            logger.log(Level.WARNING, "Unable to record one composite check", failed)
            null
        }
        completed += key
        return result
    }
}

private fun MonitoringProfile.snapshot(): MonitoringProfile = copy(
    preset = preset.copy(probes = preset.probes.toList()),
    groups = groups.map { it.copy(probeIds = it.probeIds.toSet()) },
    disabledProbeIds = disabledProbeIds.toSet(),
    networkControlProbeIds = networkControlProbeIds.toSet(),
    extendedProbeIds = extendedProbeIds.toSet(),
    template = template?.let { it.copy(components = it.components.toMap()) },
)

private fun ProbeResult.interruptedRunState(): CompositeRunState? = when (diagnosticFacts?.interruption) {
    DiagnosticInterruption.NETWORK_CHANGED -> CompositeRunState.NETWORK_CHANGED
    DiagnosticInterruption.CONTROL_CHANNEL_LOST -> CompositeRunState.INTERRUPTED
    else -> when ((this as? ProbeResult.Completed)?.outcome) {
        ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED) -> CompositeRunState.NETWORK_CHANGED
        else -> null
    }
}

private fun ProbeResult.observedSystemDnsFailure(): Boolean {
    val completed = this as? ProbeResult.Completed ?: return false
    val failure = completed.outcome as? ProbeOutcome.Failed ?: return false
    val dnsFailed = failure.reason in setOf(FailureReason.DNS, FailureReason.TIMEOUT)
    val measured = ProbePhase.DNS in completed.timing.phases ||
        diagnosticFacts?.stages.orEmpty().any { it.stage == DiagnosticStage.DNS }
    return dnsFailed && measured
}
