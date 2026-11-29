package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.probeTargetKey
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A truncated UDP answer must be allowed to fall back to TCP through the real gate. */
class DnsFallbackAdmissionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val fixedNow = Instant.parse("2026-11-29T12:00:00Z")
    private val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    @Test
    fun truncatedLocalUdpAnswerFallsBackToTcpUnderTheDefaultPolicy() = runBlocking {
        TcpDnsServer(handler = { query ->
            dnsResponse(query, answerCount = 1, answerBytes = aRecord())
        }).use { tcp ->
            UdpDnsServer(port = tcp.port, handler = { query ->
                dnsResponse(query, truncated = true)
            }).use { udp ->
                val request = ProbeRequest.DirectDns(
                    resolver = SocketEndpoint("127.0.0.1", udp.port),
                    transport = DnsTransport.UDP,
                    question = DnsQuestion("direct.test", 1),
                    expected = DnsExpectation(0, true),
                )
                val udpKey = probeTargetKey(request)
                val tcpKey = probeTargetKey(request.copy(transport = DnsTransport.TCP))
                val identity = ProbeEndpointIdentity(
                    endpointKey = "127.0.0.1",
                    infrastructureKey = "127.0.0.1",
                    admissionGroup = "local-dns",
                    approval = ProbeEndpointApproval.MANUAL_ONLY,
                    allowedProtocols = setOf(ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP),
                    allowedTargets = setOf(udpKey, tcpKey),
                )
                val store = FileAdmissionStore(File(temporary.newFolder(), "admission.json"))
                val controller = AdmissionController(
                    store,
                    MapPolicyIndex(mapOf("127.0.0.1" to identity)),
                    AdmissionPolicy(),
                    clock,
                )
                val runner = DnsProbeRunner(
                    hostResolver = HostResolver { _, _ -> error("unexpected resolver call") },
                )
                val config = ProbeConfig(
                    id = ProbeId("local-dns"),
                    name = "Local DNS",
                    request = request,
                    timeout = 3.seconds,
                )
                val target = ProbeExecutionTarget(identity, ProbeProtocol.DNS_UDP, udpKey)

                val first = runner.run(
                    ProbeRunRequest(config, network(), ProbeMode.MANUAL),
                    controller.scoped(target, ProbeMode.MANUAL),
                )

                assertEquals(ProbeOutcome.Matched, (first as ProbeResult.Completed).outcome)
                assertNotNull((first as ProbeResult.Completed).observations.dns)
                assertEquals(2, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))

                val second = runner.run(
                    ProbeRunRequest(config, network(), ProbeMode.MANUAL),
                    controller.scoped(target, ProbeMode.MANUAL),
                )

                assertEquals(
                    SkipReason.COOLDOWN,
                    (second as ProbeResult.Skipped).reason,
                )
                assertEquals(AdmissionDecision.Allowed, controller.authorizeExecution(target, ProbeMode.MANUAL))
            }
        }
    }

    private fun network() = NetworkSnapshot(
        id = NetworkId("local-test"),
        capturedAt = fixedNow,
        transports = setOf(NetworkTransport.ETHERNET),
        ipFamilies = setOf(IpFamily.IPV4),
        validation = NetworkValidation.VALIDATED,
    )
}
