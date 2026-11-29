package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.domain.normalizeHost
import java.net.URI

/**
 * One canonical key per concrete attempt target:
 * `TCP:host:port`, `TLS:host:port[:serverName]`, `HTTPS:METHOD:url`,
 * `DNS_SYSTEM:host/type`, `DNS_UDP:host:port/question/type`, `DOH:url/question/type`,
 * `DOT:host:port/serverName/question/type`, `ICMP:host:packetCount`.
 * Hosts stay in `endpointKey`/`infrastructureKey`; these keys never affect admission groups.
 */
internal object ProbeTargetKey {
    fun http(url: URI, method: HttpMethod): String =
        "${protocolOf(url)}:${method.name}:${webTargetKey(url)}"

    fun systemDns(question: DnsQuestion): String =
        "${ProbeProtocol.DNS_SYSTEM}:${question.name}/${question.recordType}"

    fun dnsBootstrap(host: String): String = "${ProbeProtocol.DNS_SYSTEM}:$host"

    fun directDns(transport: DnsTransport, resolver: SocketEndpoint, question: DnsQuestion): String =
        "${protocolOf(transport)}:${hostPort(resolver)}/${question.name}/${question.recordType}"

    fun doh(resolver: URI, question: DnsQuestion): String =
        "${ProbeProtocol.DOH}:${webTargetKey(resolver)}/${question.name}/${question.recordType}"

    fun dot(resolver: SocketEndpoint, serverName: String, question: DnsQuestion): String =
        "${ProbeProtocol.DOT}:${hostPort(resolver)}/$serverName/${question.name}/${question.recordType}"

    fun tcp(endpoint: SocketEndpoint): String =
        "${ProbeProtocol.TCP}:${hostPort(endpoint)}"

    fun tls(endpoint: SocketEndpoint, serverName: String?): String {
        val base = "${ProbeProtocol.TLS}:${hostPort(endpoint)}"
        if (serverName == null) return base
        val sni = requireNotNull(normalizeHost(serverName)) { "Server name is not normalized: $serverName" }
        return "$base:$sni"
    }

    fun icmp(host: String, packetCount: Int): String =
        "${ProbeProtocol.ICMP}:$host:$packetCount"

    /** Lower-case scheme/host, no default port, `/` for an empty path, raw query preserved. */
    private fun webTargetKey(url: URI): String {
        val scheme = requireNotNull(url.scheme).lowercase()
        val rawHost = requireNotNull(url.host).removePrefix("[").removeSuffix("]")
        val host = requireNotNull(normalizeHost(rawHost)) { "Web URL host is not normalized: $url" }
        val defaultPort = if (scheme == "https") 443 else 80
        val port = url.port.takeIf { it != -1 && it != defaultPort }?.let { ":$it" }.orEmpty()
        val path = url.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
        val query = url.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$path$query"
    }

    private fun hostPort(endpoint: SocketEndpoint): String = "${endpoint.host}:${endpoint.port}"
}

internal fun ProbeRequest.protocol(): ProbeProtocol = when (this) {
    is ProbeRequest.TcpConnect -> ProbeProtocol.TCP
    is ProbeRequest.TlsHandshake -> ProbeProtocol.TLS
    is ProbeRequest.Http -> protocolOf(url)
    is ProbeRequest.SystemDns -> ProbeProtocol.DNS_SYSTEM
    is ProbeRequest.DirectDns -> protocolOf(transport)
    is ProbeRequest.DnsOverHttps -> ProbeProtocol.DOH
    is ProbeRequest.DnsOverTls -> ProbeProtocol.DOT
    is ProbeRequest.IcmpEcho -> ProbeProtocol.ICMP
}

private fun protocolOf(url: URI): ProbeProtocol =
    if (url.scheme.equals("https", ignoreCase = true)) ProbeProtocol.HTTPS else ProbeProtocol.HTTP

private fun protocolOf(transport: DnsTransport): ProbeProtocol = when (transport) {
    DnsTransport.UDP -> ProbeProtocol.DNS_UDP
    DnsTransport.TCP -> ProbeProtocol.DNS_TCP
}
