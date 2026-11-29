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
        "TCP:${host(request.endpoint.host)}:${request.endpoint.port}"
    is ProbeRequest.TlsHandshake -> buildString {
        append("TLS:${host(request.endpoint.host)}:${request.endpoint.port}")
        request.serverName?.let { append(":${host(it)}") }
    }
    is ProbeRequest.Http ->
        "${request.url.scheme.uppercase()}:${request.method.name}:${webTargetKey(request.url)}"
    is ProbeRequest.SystemDns -> "DNS_SYSTEM:${question(request.question)}"
    is ProbeRequest.DirectDns ->
        "DNS_${request.transport.name}:${host(request.resolver.host)}:${request.resolver.port}:${question(request.question)}"
    is ProbeRequest.DnsOverHttps -> "DOH:${webTargetKey(request.resolver)}:${question(request.question)}"
    is ProbeRequest.DnsOverTls ->
        "DOT:${host(request.resolver.host)}:${request.resolver.port}:${question(request.question)}"
    is ProbeRequest.IcmpEcho -> "ICMP:${host(request.host)}:${request.packetCount}"
}

/** Disabled/preset-less catalog entries are documented GET checks, so they still get a typed key. */
internal fun catalogTargetKey(protocol: String, address: String, config: ProbeConfig?): String =
    config?.let { probeTargetKey(it.request) } ?: when (protocol) {
        "HTTP", "HTTPS" -> "$protocol:${HttpMethod.GET.name}:${webTargetKey(URI(address))}"
        else -> "$protocol:$address"
    }

internal fun webHost(url: URI): String {
    val host = requireNotNull(url.host) { "Web URL has no host: $url" }
    return host(host.removePrefix("[").removeSuffix("]"))
}

internal fun webTargetKey(url: URI): String {
    val scheme = requireNotNull(url.scheme).lowercase()
    val port = if (url.port != -1) url.port else if (scheme == "https") 443 else 80
    val path = url.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
    val query = url.rawQuery?.let { "?$it" }.orEmpty()
    return "$scheme://${webHost(url)}:$port$path$query"
}

private fun host(value: String): String =
    requireNotNull(normalizeHost(value)) { "Probe host is not normalized: $value" }

private fun question(value: DnsQuestion): String = "${host(value.name)}/${value.recordType}"
