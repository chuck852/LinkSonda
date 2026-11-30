package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticRecorder
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.diagnosticVersion
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeContractViolation
import io.github.chuck852.linksonda.domain.ProbeEndpointResolver
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.SkipReason
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ProbeNetworkSession(
    val snapshot: NetworkSnapshot,
    val statusId: String? = null,
    val isCurrent: () -> Boolean,
)

/**
 * The only production [ProbeExecutionGateway].
 *
 * Captures one network snapshot, resolves the concrete initial target, asks admission and runs
 * exactly one runner. It never persists and never reattaches a result to another network.
 * A duplicate of an in-flight canonical target is skipped as `NOT_ALLOWED` without a second
 * admission or runner call, because no retry time is known.
 */
internal class ProbeExecutionService(
    private val registry: ProbeRunnerRegistry,
    private val captureNetwork: () -> ProbeNetworkSession?,
    private val resolver: ProbeEndpointResolver,
    private val gate: ProbeAdmissionGate,
    private val clock: Clock,
    private val localAccess: ProbeLocalNetworkAccess = ProbeLocalNetworkAccess(),
) : ProbeExecutionGateway {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    override suspend fun execute(config: ProbeConfig, mode: ProbeMode): ProbeExecutionOutcome =
        checkNotNull(execute(config, mode, expectedSessionId = null))

    internal suspend fun executeInSession(config: ProbeConfig, expectedSessionId: String): ProbeExecutionOutcome? =
        execute(config, ProbeMode.BACKGROUND, expectedSessionId)

    internal fun openDiagnosticSession(
        profile: MonitoringProfile,
        point: MeasurementPoint,
        catalogVersion: String,
        expectedSessionId: String? = null,
        mode: ProbeMode = if (expectedSessionId == null) ProbeMode.MANUAL else ProbeMode.BACKGROUND,
    ): DiagnosticSession? {
        require(point.origin == MeasurementOrigin.ANDROID)
        val startedAt = clock.instant()
        val captured = captureNetwork()
        if (expectedSessionId != null && captured?.statusId != expectedSessionId) return null
        return DiagnosticSession(
            id = UUID.randomUUID().toString(),
            startedAt = startedAt,
            point = point,
            profileId = profile.id,
            profileVersion = profile.diagnosticVersion(),
            catalogVersion = catalogVersion,
            network = captured?.snapshot,
            networkSessionId = captured?.statusId,
            mode = mode,
        )
    }

    internal suspend fun executeDiagnostic(
        config: ProbeConfig,
        mode: ProbeMode,
        diagnostic: DiagnosticSession,
        onCancelled: suspend (ProbeExecutionOutcome) -> Unit,
    ): ProbeExecutionOutcome {
        require(diagnostic.point.origin == MeasurementOrigin.ANDROID)
        require(diagnostic.mode == null || diagnostic.mode == mode)
        val recorder = DiagnosticRecorder()
        try {
            return checkNotNull(
                execute(config, mode, expectedSessionId = null, diagnostic = diagnostic, recorder = recorder),
            )
        } catch (cancelled: CancellationException) {
            val partial = skipped(config, diagnostic.network, SkipReason.CANCELLED, sessionId = diagnostic.networkSessionId)
                .withDiagnostic(diagnostic, config, recorder, DiagnosticInterruption.CANCELLED)
            try {
                withContext(NonCancellable) { onCancelled(partial) }
            } catch (storageFailure: Exception) {
                cancelled.addSuppressed(storageFailure)
            }
            throw cancelled
        }
    }

    internal fun knownExecutionBlock(config: ProbeConfig): SkipReason? = when {
        registry.runnerFor(config.request) == null || !config.request.isSupportedByRunner() -> SkipReason.UNSUPPORTED
        config.request.isBlockedByLocalAccess() -> SkipReason.PERMISSION_DENIED
        else -> null
    }

    private fun ProbeRequest.isSupportedByRunner(): Boolean =
        this !is ProbeRequest.SystemDns || systemResolverFamily() != null

    private suspend fun execute(
        config: ProbeConfig,
        mode: ProbeMode,
        expectedSessionId: String?,
        diagnostic: DiagnosticSession? = null,
        recorder: DiagnosticRecorder? = null,
    ): ProbeExecutionOutcome? {
        fun enrich(outcome: ProbeExecutionOutcome, interruption: DiagnosticInterruption? = null) =
            if (diagnostic == null) outcome else outcome.withDiagnostic(diagnostic, config, checkNotNull(recorder), interruption)
        val runner = registry.runnerFor(config.request)
            ?: return enrich(skipped(config, diagnostic?.network, SkipReason.UNSUPPORTED, sessionId = diagnostic?.networkSessionId))
        if (!config.request.isSupportedByRunner()) {
            return enrich(skipped(config, diagnostic?.network, SkipReason.UNSUPPORTED, sessionId = diagnostic?.networkSessionId))
        }
        if (diagnostic != null && diagnostic.network == null) {
            return enrich(skipped(config, network = null, SkipReason.NO_NETWORK))
        }
        val captured = captureNetwork()
        if (expectedSessionId != null && captured?.statusId != expectedSessionId) return null
        if (diagnostic != null && (captured?.statusId != diagnostic.networkSessionId ||
                captured?.snapshot?.id != diagnostic.network?.id || captured?.isCurrent?.invoke() != true)
        ) {
            return enrich(
                skipped(config, diagnostic.network, SkipReason.CANCELLED, sessionId = diagnostic.networkSessionId),
                DiagnosticInterruption.NETWORK_CHANGED,
            )
        }
        val session = captured ?: return skipped(config, network = null, SkipReason.NO_NETWORK)
        val network = diagnostic?.network ?: session.snapshot
        if (config.request.isBlockedByLocalAccess()) {
            return enrich(skipped(config, network, SkipReason.PERMISSION_DENIED, sessionId = session.statusId))
        }
        val target = try {
            val endpoint = resolver.resolve(config)
            ProbeExecutionTarget(endpoint.identity, config.request.protocol(), endpoint.targetKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return enrich(skipped(config, network, SkipReason.NOT_ALLOWED, sessionId = session.statusId))
        }

        if (!inFlight.add(target.targetKey)) {
            return enrich(skipped(config, network, SkipReason.NOT_ALLOWED, sessionId = session.statusId))
        }
        try {
            val series = currentCoroutineContext()[AdmissionSeries] ?: AdmissionSeries(
                if (mode == ProbeMode.MANUAL) AdmissionSeriesKind.REFINEMENT else AdmissionSeriesKind.PERIODIC,
            )
            val decision = gate.authorizeExecution(target, mode, series)
            if (decision is AdmissionDecision.Denied) {
                return enrich(skipped(config, network, decision.reason, decision.nextAllowedAt, session.statusId))
            }
            val admission = gate.scoped(target, mode, series)
            val request = ProbeRunRequest(config, network, mode).apply {
                networkSessionId = session.statusId
                if (recorder != null) diagnostics = recorder
            }
            val remaining = series.remaining()
            val result = try {
                if (remaining < config.timeout) {
                    withTimeoutOrNull(remaining.inWholeMilliseconds) { runner.run(request, admission) }
                } else {
                    runner.run(request, admission)
                }
            } finally {
                val observed = request.diagnostics.observedTransfers()
                if (observed.isNotEmpty()) {
                    withContext(NonCancellable) {
                        admission.recordTransfer(
                            observed.sumOf { it.sentBytes },
                            observed.sumOf { it.receivedBytes },
                        )
                    }
                }
            } ?: return enrich(skipped(config, network, SkipReason.BUDGET, sessionId = session.statusId))
            currentCoroutineContext().ensureActive()
            if (result.context.probe != config.key) {
                throw ProbeContractViolation(
                    "Runner returned probe ${result.context.probe} for ${config.key}",
                )
            }
            if (result.context.networkId != network.id) {
                throw ProbeContractViolation(
                    "Runner returned network ${result.context.networkId} for ${network.id}",
                )
            }
            val networkChanged = !session.isCurrent()
            val verifiedResult = if (result is ProbeResult.Completed && networkChanged) {
                result.copy(
                    outcome = ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED),
                )
            } else {
                result
            }
            return enrich(
                ProbeExecutionOutcome(verifiedResult, network, session.statusId),
                DiagnosticInterruption.NETWORK_CHANGED.takeIf { networkChanged },
            )
        } finally {
            inFlight.remove(target.targetKey)
        }
    }

    private fun ProbeExecutionOutcome.withDiagnostic(
        diagnostic: DiagnosticSession,
        config: ProbeConfig,
        recorder: DiagnosticRecorder,
        interruption: DiagnosticInterruption?,
    ): ProbeExecutionOutcome {
        val facts = recorder.snapshot(
            config,
            config.request.protocol(),
            interruption,
            beforeMeasurement = result is ProbeResult.Skipped,
        )
        val captured = when (result) {
            is ProbeResult.Completed -> result.copy(diagnosticSession = diagnostic, diagnosticFacts = facts)
            is ProbeResult.Skipped -> result.copy(diagnosticSession = diagnostic, diagnosticFacts = facts)
        }
        return copy(result = captured)
    }

    private fun ProbeRequest.isBlockedByLocalAccess(): Boolean = when (this) {
        is ProbeRequest.TcpConnect -> localAccess.blocks(endpoint.host)
        is ProbeRequest.TlsHandshake -> localAccess.blocks(endpoint.host)
        is ProbeRequest.Http -> localAccess.blocks(url.host)
        is ProbeRequest.SystemDns -> localAccess.blocks(question.name)
        is ProbeRequest.DirectDns -> localAccess.blocks(resolver.host, dnsPort = resolver.port)
        is ProbeRequest.DnsOverHttps -> localAccess.blocks(resolver.host)
        is ProbeRequest.DnsOverTls -> localAccess.blocks(resolver.host)
        is ProbeRequest.IcmpEcho -> localAccess.blocks(host)
    }

    private fun skipped(
        config: ProbeConfig,
        network: NetworkSnapshot?,
        reason: SkipReason,
        nextAllowedAt: Instant? = null,
        sessionId: String? = null,
    ): ProbeExecutionOutcome = ProbeExecutionOutcome(
        result = ProbeResult.Skipped(
            context = ProbeContext(config.key, network?.id),
            recordedAt = clock.instant(),
            reason = reason,
            nextAllowedAt = nextAllowedAt,
        ),
        network = network,
        networkSessionId = sessionId,
    )
}
