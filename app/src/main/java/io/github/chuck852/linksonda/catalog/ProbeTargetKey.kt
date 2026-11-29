package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.normalizeHost
import java.net.URI

/**
 * One stable key per concrete target: protocol, port, path, HTTP method and DNS question/type
 * all participate. Catalog presets and admission build it through this one function, so a copy
 * or import cannot drift away from the catalog identity.
 */
fun probeTargetKey(request: ProbeRequest): String = when (request) {
    is ProbeRequest.TcpConnect ->
        "TCP:${hostPort(request.endpoint.host, request.endpoint.port)}"
    is ProbeRequest.TlsHandshake -> buildString {
        append("TLS:${hostPort(request.endpoint.host, request.endpoint.port)}")
        request.serverName?.let { append(":${host(it)}") }
    }
    is ProbeRequest.Http ->
        "${request.url.scheme.uppercase()}:${request.method.name}:${webTargetKey(request.url)}"
    is ProbeRequest.SystemDns -> "DNS_SYSTEM:${question(request.question)}"
    is ProbeRequest.DirectDns ->
        "DNS_${request.transport.name}:${hostPort(request.resolver.host, request.resolver.port)}/${question(request.question)}"
    is ProbeRequest.DnsOverHttps -> "DOH:${webTargetKey(request.resolver)}/${question(request.question)}"
    is ProbeRequest.DnsOverTls ->
        "DOT:${hostPort(request.resolver.host, request.resolver.port)}/${host(request.serverName)}/${question(request.question)}"
    is ProbeRequest.IcmpEcho -> "ICMP:${host(request.host)}:${request.packetCount}"
}

/**
 * Disabled/preset-less catalog entries still get a canonical-shaped key so target identity and
 * any future typed row agree. Their control question matches the enabled catalog DNS rows.
 */
internal fun catalogTargetKey(protocol: String, address: String, config: ProbeConfig?): String =
    config?.let { probeTargetKey(it.request) } ?: when (protocol) {
        "HTTP", "HTTPS" ->
            "$protocol:${HttpMethod.GET.name}:${webTargetKey(URI(address))}"
        "DNS_UDP", "DNS_TCP" -> {
            val (hostName, port) = socketAddress(address)
            "$protocol:${hostPort(hostName, port)}/${question(CONTROL_QUESTION)}"
        }
        "DOH" -> "DOH:${webTargetKey(URI(address))}/${question(CONTROL_QUESTION)}"
        "DOT" -> {
            val (hostName, port) = socketAddress(address)
            "DOT:${hostPort(hostName, port)}/${host(hostName)}/${question(CONTROL_QUESTION)}"
        }
        else -> "$protocol:$address"
    }

private val CONTROL_QUESTION = DnsQuestion("example.com", 1)

private fun socketAddress(address: String): Pair<String, Int> {
    val separator = address.lastIndexOf(':')
    require(separator > 0) { "Catalog socket address has no port: $address" }
    val port = requireNotNull(address.substring(separator + 1).toIntOrNull()) {
        "Catalog socket address has no numeric port: $address"
    }
    return address.substring(0, separator).removePrefix("[").removeSuffix("]") to port
}

internal fun webHost(url: URI): String {
    val host = requireNotNull(url.host) { "Web URL has no host: $url" }
    return host(host.removePrefix("[").removeSuffix("]"))
}

internal fun webTargetKey(url: URI): String {
    val scheme = requireNotNull(url.scheme).lowercase()
    val host = webHost(url)
    val authority = if (':' in host) "[$host]" else host
    val defaultPort = if (scheme == "https") 443 else 80
    val port = url.port.takeUnless { it == -1 || it == defaultPort }?.let { ":$it" }.orEmpty()
    val path = url.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
    val query = url.rawQuery?.let { "?$it" }.orEmpty()
    return "$scheme://$authority$port$path$query"
}

private fun hostPort(value: String, port: Int): String = "${host(value)}:$port"

private fun host(value: String): String =
    requireNotNull(normalizeHost(value.trim().removePrefix("[").removeSuffix("]"))) {
        "Probe host is not normalized: $value"
    }

private fun question(value: DnsQuestion): String = "${questionHost(value.name)}/${value.recordType}"

private fun questionHost(value: String): String =
    normalizeHost(value) ?: value.trim().removeSuffix(".").lowercase()
