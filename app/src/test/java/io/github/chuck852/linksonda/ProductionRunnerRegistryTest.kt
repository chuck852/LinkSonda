package io.github.chuck852.linksonda

import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import org.junit.Assert.assertNotNull
import org.junit.Test

class ProductionRunnerRegistryTest {
    @Test
    fun registryCoversEverySupportedRequestFamily() {
        val registry = productionRunnerRegistry()
        val dns = DnsQuestion("example.com", 1)
        val dnsExpectation = DnsExpectation(0, true)
        val requests = listOf(
            ProbeRequest.TcpConnect(SocketEndpoint("example.com", 443)),
            ProbeRequest.TlsHandshake(SocketEndpoint("example.com", 443), serverName = "example.com"),
            ProbeRequest.Http(
                URI("https://example.com/"),
                HttpMethod.GET,
                HttpExpectation(200..299),
            ),
            ProbeRequest.SystemDns(dns, dnsExpectation),
            ProbeRequest.DirectDns(
                SocketEndpoint("1.1.1.1", 53),
                DnsTransport.UDP,
                dns,
                dnsExpectation,
            ),
            ProbeRequest.DnsOverHttps(URI("https://dns.example.com/dns-query"), dns, dnsExpectation),
            ProbeRequest.DnsOverTls(SocketEndpoint("dns.example.com", 853), "dns.example.com", dns, dnsExpectation),
            ProbeRequest.IcmpEcho("example.com", packetCount = 1, minimumReplies = 1),
        )

        requests.forEach { request ->
            assertNotNull(request::class.simpleName, registry.runnerFor(request))
        }
    }
}
