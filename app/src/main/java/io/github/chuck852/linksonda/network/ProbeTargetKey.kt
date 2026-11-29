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
        "${ProbeProtocol.DNS_SYSTEM}:${questionKey(question)}"

    fun dnsBootstrap(host: String): String = "${ProbeProtocol.DNS_SYSTEM}:${host(host)}"

    fun directDns(transport: DnsTransport, resolver: SocketEndpoint, question: DnsQuestion): String =
        "${protocolOf(transport)}:${hostPort(resolver)}/${questionKey(question)}"

    fun doh(resolver: URI, question: DnsQuestion): String =
        "${ProbeProtocol.DOH}:${webTargetKey(resolver)}/${questionKey(question)}"

    fun dot(resolver: SocketEndpoint, serverName: String, question: DnsQuestion): String =
        "${ProbeProtocol.DOT}:${hostPort(resolver)}/${host(serverName)}/${questionKey(question)}"

    fun tcp(endpoint: SocketEndpoint): String =
        "${ProbeProtocol.TCP}:${hostPort(endpoint)}"

    fun tls(endpoint: SocketEndpoint, serverName: String?): String {
        val base = "${ProbeProtocol.TLS}:${hostPort(endpoint)}"
        if (serverName == null) return base
        return "$base:${host(serverName)}"
    }

    fun icmp(host: String, packetCount: Int): String =
        "${ProbeProtocol.ICMP}:${host(host)}:$packetCount"

    /** Lower-case scheme/host, no default port, `/` for an empty path, raw query preserved. */
    private fun webTargetKey(url: URI): String {
        val scheme = requireNotNull(url.scheme).lowercase()
        val rawHost = requireNotNull(url.host).removePrefix("[").removeSuffix("]")
        val host = host(rawHost)
        val defaultPort = if (scheme == "https") 443 else 80
        val port = url.port.takeIf { it != -1 && it != defaultPort }?.let { ":$it" }.orEmpty()
        val path = url.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
        val query = url.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$path$query"
    }

    private fun hostPort(endpoint: SocketEndpoint): String = "${host(endpoint.host)}:${endpoint.port}"

    private fun host(value: String): String =
        requireNotNull(normalizeHost(value.trim().removePrefix("[").removeSuffix("]"))) {
            "Probe host is not normalized: $value"
        }

    private fun questionKey(value: DnsQuestion): String =
        "${normalizeHost(value.name) ?: value.name.trim().removeSuffix(".").lowercase()}/${value.recordType}"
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

internal fun protocolOf(url: URI): ProbeProtocol =
    if (url.scheme.equals("https", ignoreCase = true)) ProbeProtocol.HTTPS else ProbeProtocol.HTTP

private fun protocolOf(transport: DnsTransport): ProbeProtocol = when (transport) {
    DnsTransport.UDP -> ProbeProtocol.DNS_UDP
    DnsTransport.TCP -> ProbeProtocol.DNS_TCP
}
