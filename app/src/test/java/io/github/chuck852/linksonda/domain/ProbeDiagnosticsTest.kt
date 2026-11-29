package io.github.chuck852.linksonda.domain

import java.net.URI
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeDiagnosticsTest {
    private val now = Instant.parse("2026-11-29T17:00:00Z")
    private val network = NetworkSnapshot(
        id = NetworkId("wifi"),
        capturedAt = now.minusSeconds(60),
        transports = setOf(NetworkTransport.WIFI),
        ipFamilies = setOf(IpFamily.IPV4, IpFamily.IPV6),
        validation = NetworkValidation.VALIDATED,
    )
    private val question = DnsQuestion("example.test", 1)
    private val dnsExpectation = DnsExpectation(responseCode = 0, requiresAnswer = true)
    private val endpoint = SocketEndpoint("example.test", 443)
    private val http = ProbeRequest.Http(URI("https://example.test/health"), HttpMethod.GET, HttpExpectation(200..299))

    @Test
    fun dnsNeedsAConfirmedContrastOnTheSameQuestionAndExpectation() {
        val system = probe(
            id = "system",
            request = ProbeRequest.SystemDns(question.copy(name = "EXAMPLE.test."), dnsExpectation),
            outcome = ProbeOutcome.Failed(FailureReason.DNS),
            confirmation = ProbeStatus.DOWN,
        )
        val alternative = ProbeRequest.DirectDns(
            resolver = SocketEndpoint("198.51.100.10", 53),
            transport = DnsTransport.UDP,
            question = question,
            expected = dnsExpectation,
        )
        val response = ProbeObservations(dns = DnsObservation(responseCode = 0, answerCount = 1))
        val matched = probe("positive", alternative, observations = response)

        val comparison = find(HypothesisKind.DNS_FAILURE, system, matched)
        assertEquals(DiagnosticBasis.SYSTEM_DNS_CONTRAST, comparison.basis)
        assertEquals(listOf(system.result, matched.result), comparison.evidence.map { it.result })
        assertEquals(listOf(ProbeProtocol.DNS_SYSTEM, ProbeProtocol.DNS_UDP), comparison.evidence.map { it.protocol })
        assertEquals(setOf("Controls"), comparison.evidence.map { it.groupName }.toSet())

        val unrelated = listOf(
            system.copy(confirmedStatus = ProbeStatus.UP) to matched,
            system to matched.copy(confirmedStatus = ProbeStatus.UNKNOWN),
            system to probe("other-type", alternative.copy(question = question.copy(recordType = 28))),
            system to probe("other-expectation", alternative.copy(expected = dnsExpectation.copy(requiresAnswer = false))),
            system to probe("restricted", alternative, ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED)),
        )
        for ((failure, control) in unrelated) {
            assertEquals(DiagnosticBasis.INSUFFICIENT, find(HypothesisKind.DNS_FAILURE, failure, control).basis)
        }
    }

    @Test
    fun tcpTlsContrastNeedsTheSameEndpointAndMeasuredIpFamily() {
        val ipv4 = ProbeObservations(connectedIpFamily = IpFamily.IPV4)
        val tcp = probe("tcp", ProbeRequest.TcpConnect(endpoint), observations = ipv4)
        val tlsRequest = ProbeRequest.TlsHandshake(endpoint)
        val tls = probe(
            "tls",
            tlsRequest,
            ProbeOutcome.Failed(FailureReason.TLS),
            ProbeStatus.DOWN,
            observations = ipv4,
        )
        val comparison = find(HypothesisKind.PROTOCOL_FILTERING, tcp, tls)
        assertEquals(DiagnosticBasis.TCP_TLS_CONTRAST, comparison.basis)
        assertEquals(listOf(tcp.result, tls.result), comparison.evidence.map { it.result })

        val unclear = listOf(
            probe("no-family", tlsRequest, ProbeOutcome.Failed(FailureReason.TLS), ProbeStatus.DOWN),
            probe(
                "ipv6",
                tlsRequest,
                ProbeOutcome.Failed(FailureReason.TLS),
                ProbeStatus.DOWN,
                observations = ipv4.copy(connectedIpFamily = IpFamily.IPV6),
            ),
            probe(
                "other-endpoint",
                tlsRequest.copy(endpoint = endpoint.copy(port = 8443)),
                ProbeOutcome.Failed(FailureReason.TLS),
                ProbeStatus.DOWN,
                observations = ipv4,
            ),
            probe("timeout", tlsRequest, ProbeOutcome.Failed(FailureReason.TIMEOUT), ProbeStatus.DOWN, observations = ipv4),
        )
        for (failure in unclear) {
            assertEquals(DiagnosticBasis.INSUFFICIENT, find(HypothesisKind.PROTOCOL_FILTERING, tcp, failure).basis)
        }
        val handshakeTimeout = probe(
            "handshake-timeout",
            tlsRequest,
            ProbeOutcome.Failed(FailureReason.TIMEOUT),
            ProbeStatus.DOWN,
            observations = ipv4,
            phases = setOf(ProbePhase.TLS_HANDSHAKE),
        )
        assertEquals(
            DiagnosticBasis.TCP_TLS_CONTRAST,
            find(HypothesisKind.PROTOCOL_FILTERING, tcp, handshakeTimeout).basis,
        )
    }

    @Test
    fun captivePortalUsesAndroidsMeasuredValidationFlag() {
        for (validation in NetworkValidation.entries) {
            val snapshot = network.copy(validation = validation)
            val portal = find(HypothesisKind.CAPTIVE_PORTAL, network = snapshot)
            val expected = if (validation == NetworkValidation.CAPTIVE_PORTAL) {
                DiagnosticBasis.ANDROID_CAPTIVE_PORTAL
            } else {
                DiagnosticBasis.INSUFFICIENT
            }
            assertEquals(expected, portal.basis)
            assertEquals(snapshot, portal.network)
            assertEquals(now, portal.evaluatedAt)
            assertTrue(portal.evidence.isEmpty())
        }
    }

    @Test
    fun httpServerErrorKeepsTheResponseSeparateFromTheConfirmedProbeStatus() {
        val failure = probe(
            "http-500",
            http,
            ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS),
            confirmation = ProbeStatus.UP,
            observations = ProbeObservations(http = HttpObservation(500)),
        )
        val service = find(HypothesisKind.SERVICE_FAILURE, failure)
        assertEquals(DiagnosticBasis.HTTP_SERVER_ERROR, service.basis)
        assertEquals(failure.result, service.evidence.single().result)
        assertEquals(500, service.evidence.single().result.observations.http?.statusCode)

        val neutral = listOf(
            probe(
                "restricted",
                http,
                ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED),
                observations = ProbeObservations(http = HttpObservation(503)),
            ),
            probe(
                "challenge",
                http,
                ProbeOutcome.Restricted(RestrictionReason.CHALLENGE),
                observations = ProbeObservations(http = HttpObservation(403)),
            ),
            probe(
                "inconclusive",
                http,
                ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED),
                observations = ProbeObservations(http = HttpObservation(500)),
            ),
            probe(
                "expected",
                http.copy(expected = HttpExpectation(500..500)),
                observations = ProbeObservations(http = HttpObservation(500)),
            ),
        )
        for (result in neutral) {
            val explanation = find(HypothesisKind.SERVICE_FAILURE, result)
            assertEquals(DiagnosticBasis.INSUFFICIENT, explanation.basis)
            assertEquals(result.result, explanation.evidence.single().result)
        }
    }

    @Test
    fun otherContextsAndFutureRowsCannotSupplyEvidence() {
        val failure = probe(
            "http",
            http,
            ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS),
            confirmation = ProbeStatus.DOWN,
            observations = ProbeObservations(http = HttpObservation(500)),
        )
        val result = requireNotNull(failure.result)
        val unsuitable = listOf(
            failure.copy(result = result.copy(context = result.context.copy(networkId = NetworkId("mobile")))),
            failure.copy(config = failure.config.update(timeout = 10.seconds)),
            failure.copy(result = result.copy(recordedAt = now.plusSeconds(1))),
        )
        for (probe in unsuitable) {
            val service = find(HypothesisKind.SERVICE_FAILURE, probe)
            assertEquals(DiagnosticBasis.INSUFFICIENT, service.basis)
            assertTrue(service.evidence.isEmpty())
        }
        val region = find(
            HypothesisKind.REGIONAL_RESTRICTION,
            failure.copy(groupName = "Global"),
            probe("passing", http).copy(groupName = "RU"),
        )
        assertEquals(DiagnosticBasis.INSUFFICIENT, region.basis)
        val noNetwork = explainProbeDiagnostics(null, listOf(failure), now)
        assertEquals(HypothesisKind.entries.toSet(), noNetwork.map { it.kind }.toSet())
        assertTrue(noNetwork.all { it.basis == DiagnosticBasis.INSUFFICIENT && it.evidence.isEmpty() })
    }

    private fun find(
        kind: HypothesisKind,
        vararg probes: DiagnosticProbe,
        network: NetworkSnapshot = this.network,
    ): ProbeDiagnostic = explainProbeDiagnostics(network, probes.toList(), now).single { it.kind == kind }

    private fun probe(
        id: String,
        request: ProbeRequest,
        outcome: ProbeOutcome = ProbeOutcome.Matched,
        confirmation: ProbeStatus = ProbeStatus.UP,
        observations: ProbeObservations = ProbeObservations(),
        phases: Set<ProbePhase> = emptySet(),
    ): DiagnosticProbe {
        val config = ProbeConfig(ProbeId(id), id, request, 5.seconds)
        return DiagnosticProbe(
            config = config,
            groupName = "Controls",
            result = ProbeResult.Completed(
                context = ProbeContext(config.key, network.id),
                recordedAt = now.minusSeconds(5),
                timing = ProbeTiming(20.milliseconds, phases.associateWith { 1.milliseconds }),
                outcome = outcome,
                observations = observations,
            ),
            confirmedStatus = confirmation,
        )
    }
}
