package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI

/**
 * Concrete attempt keys: `PROTOCOL:shape`, where the shape keeps the method or question so two
 * different requests never share a key. Hosts stay in `endpointKey`/`infrastructureKey`.
 */
internal object ProbeTargetKey {
    fun http(url: URI, method: HttpMethod): String =
        "${protocolOf(url)}:${method.name} ${normalizedUrl(url)}"

    fun systemDns(question: DnsQuestion): String =
        "${ProbeProtocol.DNS_SYSTEM}:${question.name}/${question.recordType}"

    fun dnsBootstrap(host: String): String = "${ProbeProtocol.DNS_SYSTEM}:$host"

    fun directDns(transport: DnsTransport, resolver: SocketEndpoint, question: DnsQuestion): String =
        "${protocolOf(transport)}:${hostPort(resolver)}/${question.name}/${question.recordType}"

    fun doh(resolver: URI, question: DnsQuestion): String =
        "${ProbeProtocol.DOH}:${normalizedUrl(resolver)}/${question.name}/${question.recordType}"

    fun dot(resolver: SocketEndpoint, serverName: String, question: DnsQuestion): String =
        "${ProbeProtocol.DOT}:${hostPort(resolver)}/$serverName/${question.name}/${question.recordType}"

    fun socket(protocol: ProbeProtocol, endpoint: SocketEndpoint): String =
        "$protocol:${hostPort(endpoint)}"

    fun icmp(host: String): String = "${ProbeProtocol.ICMP}:$host"

    private fun normalizedUrl(url: URI): String {
        val host = url.host.lowercase().let { if (':' in it) "[$it]" else it }
        val port = if (url.port == -1) "" else ":${url.port}"
        val query = url.rawQuery?.let { "?$it" }.orEmpty()
        return "${url.scheme.lowercase()}://$host$port${url.rawPath.orEmpty()}$query"
    }

    private fun hostPort(endpoint: SocketEndpoint): String {
        val host = if (':' in endpoint.host) "[${endpoint.host}]" else endpoint.host
        return "$host:${endpoint.port}"
    }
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
