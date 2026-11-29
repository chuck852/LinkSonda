package io.github.chuck852.linksonda.domain

import java.time.Instant

enum class DiagnosticBasis {
    INSUFFICIENT,
    SYSTEM_DNS_CONTRAST,
    TCP_TLS_CONTRAST,
    ANDROID_CAPTIVE_PORTAL,
    HTTP_SERVER_ERROR,
}

data class ProbeDiagnosticEvidence(
    val probeName: String,
    val groupName: String,
    val protocol: ProbeProtocol,
    val result: ProbeResult.Completed,
)

data class ProbeDiagnostic(
    val kind: HypothesisKind,
    val basis: DiagnosticBasis,
    val evidence: List<ProbeDiagnosticEvidence>,
    val network: NetworkSnapshot?,
    val evaluatedAt: Instant,
)

internal data class DiagnosticProbe(
    val config: ProbeConfig,
    val groupName: String,
    val result: ProbeResult.Completed?,
    val confirmedStatus: ProbeStatus,
)

/** Takes the latest fresh outcomes of enabled checks in the current network session. */
internal fun explainProbeDiagnostics(
    network: NetworkSnapshot?,
    probes: List<DiagnosticProbe>,
    now: Instant,
): List<ProbeDiagnostic> {
    val currentNetwork = network?.takeIf { it.capturedAt <= now }
    val observed = probes.mapNotNull { probe ->
        val result = probe.result ?: return@mapNotNull null
        if (result.context != ProbeContext(probe.config.key, currentNetwork?.id) || result.recordedAt > now) {
            return@mapNotNull null
        }
        ObservedProbe(probe, result)
    }.sortedByDescending { it.result.recordedAt }

    val dns = systemDnsComparison(observed)
    val tls = tlsComparison(observed)
    val serverError = observed.firstOrNull { it.isHttpServerError() }
    val latestHttp = observed.firstOrNull { it.request is ProbeRequest.Http }

    fun diagnostic(
        kind: HypothesisKind,
        basis: DiagnosticBasis,
        evidence: List<ObservedProbe> = emptyList(),
    ) = ProbeDiagnostic(kind, basis, evidence.map { it.evidence() }, currentNetwork, now)

    return listOf(
        diagnostic(HypothesisKind.DNS_FAILURE, dns.basis, dns.evidence),
        diagnostic(HypothesisKind.PROTOCOL_FILTERING, tls.basis, tls.evidence),
        diagnostic(
            HypothesisKind.CAPTIVE_PORTAL,
            if (currentNetwork?.validation == NetworkValidation.CAPTIVE_PORTAL) {
                DiagnosticBasis.ANDROID_CAPTIVE_PORTAL
            } else {
                DiagnosticBasis.INSUFFICIENT
            },
        ),
        // Profile group names do not establish that independently verified regional controls ran.
        diagnostic(HypothesisKind.REGIONAL_RESTRICTION, DiagnosticBasis.INSUFFICIENT),
        diagnostic(
            HypothesisKind.SERVICE_FAILURE,
            if (serverError == null) DiagnosticBasis.INSUFFICIENT else DiagnosticBasis.HTTP_SERVER_ERROR,
            listOfNotNull(serverError ?: latestHttp),
        ),
    )
}

private data class ObservedProbe(val probe: DiagnosticProbe, val result: ProbeResult.Completed) {
    val request: ProbeRequest get() = probe.config.request
    val failedReason: FailureReason? get() = (result.outcome as? ProbeOutcome.Failed)?.reason
    val matched: Boolean get() = probe.confirmedStatus == ProbeStatus.UP && result.outcome == ProbeOutcome.Matched

    fun evidence() = ProbeDiagnosticEvidence(probe.config.name, probe.groupName, request.diagnosticProtocol(), result)

    fun isHttpServerError(): Boolean =
        request is ProbeRequest.Http &&
            failedReason == FailureReason.UNEXPECTED_HTTP_STATUS &&
            result.observations.http?.let { it.statusCode in 500..599 } == true
}

private data class Comparison(val basis: DiagnosticBasis, val evidence: List<ObservedProbe>)

private fun systemDnsComparison(observed: List<ObservedProbe>): Comparison {
    val failures = observed.filter {
        it.request is ProbeRequest.SystemDns &&
            it.probe.confirmedStatus == ProbeStatus.DOWN &&
            it.failedReason == FailureReason.DNS
    }
    val alternatives = observed.filter {
        it.matched && it.request !is ProbeRequest.SystemDns && it.request.dnsQuery() != null
    }.groupBy { it.request.dnsQuery() }
    for (failure in failures) {
        val alternative = alternatives[failure.request.dnsQuery()]?.firstOrNull() ?: continue
        return Comparison(DiagnosticBasis.SYSTEM_DNS_CONTRAST, listOf(failure, alternative))
    }
    return Comparison(
        DiagnosticBasis.INSUFFICIENT,
        listOfNotNull(
            observed.firstOrNull { it.request is ProbeRequest.SystemDns },
            observed.firstOrNull { it.request !is ProbeRequest.SystemDns && it.request.dnsQuery() != null },
        ),
    )
}

private fun tlsComparison(observed: List<ObservedProbe>): Comparison {
    val tcp = observed.filter { it.request is ProbeRequest.TcpConnect && it.matched }
        .groupBy(ObservedProbe::connectedEndpoint)
    val tlsFailures = observed.filter {
        it.request is ProbeRequest.TlsHandshake &&
            it.probe.confirmedStatus == ProbeStatus.DOWN &&
            (it.failedReason == FailureReason.TLS ||
                it.failedReason == FailureReason.TIMEOUT && ProbePhase.TLS_HANDSHAKE in it.result.timing.phases)
    }
    for (failure in tlsFailures) {
        val endpoint = failure.connectedEndpoint() ?: continue
        val control = tcp[endpoint]?.firstOrNull() ?: continue
        return Comparison(DiagnosticBasis.TCP_TLS_CONTRAST, listOf(control, failure))
    }
    return Comparison(
        DiagnosticBasis.INSUFFICIENT,
        listOfNotNull(
            observed.firstOrNull { it.request is ProbeRequest.TcpConnect },
            observed.firstOrNull { it.request is ProbeRequest.TlsHandshake },
        ),
    )
}

private data class ConnectedEndpoint(val host: String, val port: Int, val family: IpFamily)

private fun ObservedProbe.connectedEndpoint(): ConnectedEndpoint? {
    val endpoint = when (val config = request) {
        is ProbeRequest.TcpConnect -> config.endpoint
        is ProbeRequest.TlsHandshake -> config.endpoint
        else -> return null
    }
    val host = normalizeHost(endpoint.host) ?: return null
    val family = result.observations.connectedIpFamily ?: return null
    return ConnectedEndpoint(host, endpoint.port, family)
}

private data class DnsQuery(val name: String, val recordType: Int, val expectation: DnsExpectation)

private fun ProbeRequest.dnsQuery(): DnsQuery? {
    val (question, expectation) = when (this) {
        is ProbeRequest.SystemDns -> question to expected
        is ProbeRequest.DirectDns -> question to expected
        is ProbeRequest.DnsOverHttps -> question to expected
        is ProbeRequest.DnsOverTls -> question to expected
        else -> return null
    }
    val name = normalizeHost(question.name) ?: return null
    return DnsQuery(name, question.recordType, expectation)
}

private fun ProbeRequest.diagnosticProtocol(): ProbeProtocol = when (this) {
    is ProbeRequest.TcpConnect -> ProbeProtocol.TCP
    is ProbeRequest.TlsHandshake -> ProbeProtocol.TLS
    is ProbeRequest.Http -> if (url.scheme.equals("https", ignoreCase = true)) ProbeProtocol.HTTPS else ProbeProtocol.HTTP
    is ProbeRequest.SystemDns -> ProbeProtocol.DNS_SYSTEM
    is ProbeRequest.DirectDns -> if (transport == DnsTransport.TCP) ProbeProtocol.DNS_TCP else ProbeProtocol.DNS_UDP
    is ProbeRequest.DnsOverHttps -> ProbeProtocol.DOH
    is ProbeRequest.DnsOverTls -> ProbeProtocol.DOT
    is ProbeRequest.IcmpEcho -> ProbeProtocol.ICMP
}
