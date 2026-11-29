package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.catalog.CatalogExecutionSource
import io.github.chuck852.linksonda.catalog.SYSTEM_DNS
import io.github.chuck852.linksonda.catalog.probeTargetKey
import io.github.chuck852.linksonda.catalog.webHost
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpoint
import io.github.chuck852.linksonda.domain.ProbeEndpointResolver
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest

/**
 * The only config-to-identity bridge: it derives one concrete primary attempt and resolves it
 * through the same [CatalogExecutionSource] that exposes the presets.
 */
class CatalogProbeEndpointResolver(
    private val catalog: CatalogExecutionSource = BuiltInCatalogExecutionSource,
) : ProbeEndpointResolver {
    override fun resolve(config: ProbeConfig): ProbeEndpoint {
        val attempt = primaryAttempt(config.request)
        return ProbeEndpoint(
            targetKey = attempt.targetKey,
            identity = requireNotNull(catalog.policyFor(attempt)) {
                "Probe ${config.id.value} has no resolvable endpoint policy"
            },
        )
    }

    private fun primaryAttempt(request: ProbeRequest): ProbeAttempt {
        val (protocol, endpoint, infrastructure) = when (request) {
            is ProbeRequest.TcpConnect ->
                Triple(ProbeProtocol.TCP, request.endpoint.host, request.endpoint.host)
            is ProbeRequest.TlsHandshake ->
                Triple(ProbeProtocol.TLS, request.endpoint.host, request.endpoint.host)
            is ProbeRequest.Http -> {
                val protocol = if (request.url.scheme.equals("https", true)) {
                    ProbeProtocol.HTTPS
                } else {
                    ProbeProtocol.HTTP
                }
                val host = webHost(request.url)
                Triple(protocol, host, host)
            }
            is ProbeRequest.SystemDns ->
                Triple(ProbeProtocol.DNS_SYSTEM, request.question.name, SYSTEM_DNS)
            is ProbeRequest.DirectDns -> {
                val protocol = when (request.transport) {
                    DnsTransport.UDP -> ProbeProtocol.DNS_UDP
                    DnsTransport.TCP -> ProbeProtocol.DNS_TCP
                }
                Triple(protocol, request.resolver.host, request.resolver.host)
            }
            is ProbeRequest.DnsOverHttps -> {
                val host = webHost(request.resolver)
                Triple(ProbeProtocol.DOH, host, host)
            }
            is ProbeRequest.DnsOverTls ->
                Triple(ProbeProtocol.DOT, request.resolver.host, request.resolver.host)
            is ProbeRequest.IcmpEcho ->
                Triple(ProbeProtocol.ICMP, request.host, request.host)
        }
        return ProbeAttempt(
            targetKey = probeTargetKey(request),
            protocol = protocol,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = endpoint,
            infrastructureKey = infrastructure,
        )
    }
}
