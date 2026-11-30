package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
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
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    private suspend fun execute(
        config: ProbeConfig,
        mode: ProbeMode,
        expectedSessionId: String?,
    ): ProbeExecutionOutcome? {
        val runner = registry.runnerFor(config.request)
            ?: return skipped(config, network = null, SkipReason.UNSUPPORTED)
        val captured = captureNetwork()
        if (expectedSessionId != null && captured?.statusId != expectedSessionId) return null
        val session = captured ?: return skipped(config, network = null, SkipReason.NO_NETWORK)
        val network = session.snapshot
        if (config.request.isBlockedByLocalAccess()) {
            return skipped(config, network, SkipReason.PERMISSION_DENIED, sessionId = session.statusId)
        }
        val target = try {
            val endpoint = resolver.resolve(config)
            ProbeExecutionTarget(endpoint.identity, config.request.protocol(), endpoint.targetKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return skipped(config, network, SkipReason.NOT_ALLOWED, sessionId = session.statusId)
        }

        if (!inFlight.add(target.targetKey)) {
            return skipped(config, network, SkipReason.NOT_ALLOWED, sessionId = session.statusId)
        }
        try {
            val series = currentCoroutineContext()[AdmissionSeries] ?: AdmissionSeries(
                if (mode == ProbeMode.MANUAL) AdmissionSeriesKind.REFINEMENT else AdmissionSeriesKind.PERIODIC,
            )
            val decision = gate.authorizeExecution(target, mode, series)
            if (decision is AdmissionDecision.Denied) {
                return skipped(config, network, decision.reason, decision.nextAllowedAt, session.statusId)
            }
            val admission = gate.scoped(target, mode, series)
            val request = ProbeRunRequest(config, network, mode).apply {
                networkSessionId = session.statusId
            }
            val remaining = series.remaining()
            val result = if (remaining < config.timeout) {
                withTimeoutOrNull(remaining.inWholeMilliseconds) { runner.run(request, admission) }
                    ?: return skipped(config, network, SkipReason.BUDGET, sessionId = session.statusId)
            } else {
                runner.run(request, admission)
            }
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
            val verifiedResult = if (result is ProbeResult.Completed && !session.isCurrent()) {
                result.copy(
                    outcome = ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED),
                )
            } else {
                result
            }
            return ProbeExecutionOutcome(verifiedResult, network, session.statusId)
        } finally {
            inFlight.remove(target.targetKey)
        }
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
