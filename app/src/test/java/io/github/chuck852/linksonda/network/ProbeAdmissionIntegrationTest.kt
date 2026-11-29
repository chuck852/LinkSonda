package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.catalog.probeTargetKey
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeObservations
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Production-policy check: real store, real catalog source and the default [AdmissionPolicy].
 * Only the network edge is faked, so the test exercises the same gate the app uses.
 */
class ProbeAdmissionIntegrationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-11-29T12:00:00Z")
    private val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val network = NetworkSnapshot(
        id = NetworkId("test-network"),
        capturedAt = fixedNow,
        transports = setOf(NetworkTransport.WIFI),
        ipFamilies = setOf(IpFamily.IPV4),
        validation = NetworkValidation.VALIDATED,
    )
    private val config = ProbeConfig(
        id = ProbeId("catalog:google-public-dns-udp"),
        name = "Google Public DNS (UDP)",
        request = ProbeRequest.DirectDns(
            resolver = SocketEndpoint("8.8.8.8", 53),
            transport = DnsTransport.UDP,
            question = DnsQuestion("example.com", 1),
            expected = DnsExpectation(0, true),
        ),
        timeout = 5.seconds,
    )

    @Test
    fun oneRunMayUsePrimaryBootstrapAndTransportButTheNextRunCoolsDown() = runBlocking {
        val store = FileAdmissionStore(File(temporary.newFolder(), "admission.json"))
        val controller = AdmissionController(
            store,
            BuiltInCatalogExecutionSource,
            AdmissionPolicy(),
            clock,
        )
        val runner = MultiHopFakeRunner()
        val service = ProbeExecutionService(
            registry = ProbeRunnerRegistry(mapOf(ProbeRequest.DirectDns::class to runner)),
            snapshots = FixedSnapshots(network),
            resolver = CatalogProbeEndpointResolver(),
            gate = controller,
            clock = clock,
        )

        val first = service.execute(config, ProbeMode.MANUAL)

        assertEquals(ProbeOutcome.Matched, (first.result as ProbeResult.Completed).outcome)
        assertEquals(1, runner.calls)
        assertEquals(
            listOf(AdmissionDecision.Allowed, AdmissionDecision.Allowed, AdmissionDecision.Allowed),
            runner.decisions,
        )
        assertEquals(3, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))

        val second = service.execute(config, ProbeMode.MANUAL)

        val skipped = second.result as ProbeResult.Skipped
        assertEquals(SkipReason.COOLDOWN, skipped.reason)
        assertEquals(fixedNow.plusSeconds(300), skipped.nextAllowedAt)
        assertEquals(2, runner.calls)
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, fixedNow.plusSeconds(300)),
            runner.decisions.last(),
        )
        assertEquals(3, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    private class MultiHopFakeRunner : ProbeRunner {
        var calls = 0
        val decisions = mutableListOf<AdmissionDecision>()

        override suspend fun run(request: ProbeRunRequest, admission: ProbeAdmission): ProbeResult {
            calls += 1
            val primary = ProbeAttempt(
                targetKey = probeTargetKey(request.config.request),
                protocol = request.config.request.protocol(),
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "8.8.8.8",
                infrastructureKey = "8.8.8.8",
            )
            val bootstrap = ProbeAttempt(
                targetKey = "DNS_SYSTEM:8.8.8.8",
                protocol = ProbeProtocol.DNS_SYSTEM,
                role = ProbeAttemptRole.DNS_BOOTSTRAP,
                endpointKey = "8.8.8.8",
                infrastructureKey = "system-dns",
            )
            val transport = primary.copy(role = ProbeAttemptRole.TRANSPORT)
            for (attempt in listOf(primary, bootstrap, transport)) {
                val decision = admission.authorize(attempt)
                decisions += decision
                if (decision is AdmissionDecision.Denied) {
                    return ProbeResult.Skipped(
                        context = request.context,
                        recordedAt = request.network.capturedAt,
                        reason = decision.reason,
                        nextAllowedAt = decision.nextAllowedAt,
                    )
                }
            }
            return ProbeResult.Completed(
                context = request.context,
                recordedAt = request.network.capturedAt,
                timing = ProbeTiming(elapsed = 20.seconds),
                outcome = ProbeOutcome.Matched,
                observations = ProbeObservations(),
            )
        }
    }

    private class FixedSnapshots(private val snapshot: NetworkSnapshot) : NetworkSnapshotProvider {
        override val current = MutableStateFlow(snapshot)

        override suspend fun capture(): NetworkSnapshot = snapshot
    }
}
