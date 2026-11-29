package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeContractViolation
import io.github.chuck852.linksonda.domain.ProbeEndpointResolver
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.SkipReason
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    private val snapshots: NetworkSnapshotProvider,
    private val resolver: ProbeEndpointResolver,
    private val gate: ProbeAdmissionGate,
    private val clock: Clock,
) : ProbeExecutionGateway {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    override suspend fun execute(config: ProbeConfig, mode: ProbeMode): ProbeExecutionOutcome {
        val runner = registry.runnerFor(config.request)
            ?: return skipped(config, network = null, SkipReason.UNSUPPORTED)
        val network = snapshots.capture()
            ?: return skipped(config, network = null, SkipReason.NO_NETWORK)
        val target = try {
            val endpoint = resolver.resolve(config)
            ProbeExecutionTarget(endpoint.identity, config.request.protocol(), endpoint.targetKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return skipped(config, network, SkipReason.NOT_ALLOWED)
        }

        if (!inFlight.add(target.targetKey)) {
            return skipped(config, network, SkipReason.NOT_ALLOWED)
        }
        try {
            val decision = gate.authorizeExecution(target, mode)
            if (decision is AdmissionDecision.Denied) {
                return skipped(config, network, decision.reason, decision.nextAllowedAt)
            }
            val result = runner.run(
                ProbeRunRequest(config, network, mode),
                gate.scoped(target, mode),
            )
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
            return ProbeExecutionOutcome(result, network)
        } finally {
            inFlight.remove(target.targetKey)
        }
    }

    private fun skipped(
        config: ProbeConfig,
        network: NetworkSnapshot?,
        reason: SkipReason,
        nextAllowedAt: Instant? = null,
    ): ProbeExecutionOutcome = ProbeExecutionOutcome(
        result = ProbeResult.Skipped(
            context = ProbeContext(config.key, network?.id),
            recordedAt = clock.instant(),
            reason = reason,
            nextAllowedAt = nextAllowedAt,
        ),
        network = network,
    )
}
