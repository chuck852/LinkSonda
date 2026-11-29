package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.probeTargetKey
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeTargetKeyTest {
    @Test
    fun httpKeyOmitDefaultPortAndKeepsMethodPathAndRawQuery() {
        assertEquals(
            "HTTPS:GET:https://example.test/a%2Fb?q=1",
            ProbeTargetKey.http(URI("HTTPS://Example.TEST:443/a%2Fb?q=1"), HttpMethod.GET),
        )
        assertEquals(
            "HTTP:HEAD:http://example.test/",
            ProbeTargetKey.http(URI("http://example.test"), HttpMethod.HEAD),
        )
        assertEquals(
            "HTTPS:GET:https://example.test:8443/resource",
            ProbeTargetKey.http(URI("https://example.test:8443/resource"), HttpMethod.GET),
        )
    }

    @Test
    fun tcpTlsAndIcmpKeysCarryTheConcreteShape() {
        assertEquals("TCP:example.test:443", ProbeTargetKey.tcp(SocketEndpoint("example.test", 443)))
        assertEquals(
            "TLS:example.test:443",
            ProbeTargetKey.tls(SocketEndpoint("example.test", 443), serverName = null),
        )
        assertEquals(
            "TLS:example.test:443:localhost",
            ProbeTargetKey.tls(SocketEndpoint("example.test", 443), serverName = "LocalHost"),
        )
        assertEquals("ICMP:example.test:4", ProbeTargetKey.icmp("example.test", packetCount = 4))
    }

    @Test
    fun equivalentHostQuestionAndResolverFormsCollapse() {
        assertEquals(
            "TCP:example.test:443",
            ProbeTargetKey.tcp(SocketEndpoint("Example.TEST.", 443)),
        )
        assertEquals(
            "TLS:example.test:443:dns.example.test",
            ProbeTargetKey.tls(SocketEndpoint("Example.TEST.", 443), "DNS.Example.TEST."),
        )
        assertEquals(
            "DNS_UDP:dns.example.test:53/example.test/28",
            ProbeTargetKey.directDns(
                transport = DnsTransport.UDP,
                resolver = SocketEndpoint("DNS.Example.TEST.", 53),
                question = DnsQuestion("Example.TEST.", 28),
            ),
        )
        assertEquals(
            "DOH:https://dns.example.test/dns-query/example.test/1",
            ProbeTargetKey.doh(
                URI("https://DNS.Example.TEST:443/dns-query"),
                DnsQuestion("Example.TEST.", 1),
            ),
        )
        assertEquals(
            "ICMP:example.test:4",
            ProbeTargetKey.icmp("Example.TEST.", packetCount = 4),
        )
    }

    @Test
    fun catalogAndNetworkBuildersAgreeOnEquivalentForms() {
        val requests = listOf(
            ProbeRequest.TcpConnect(SocketEndpoint("Example.TEST.", 443)),
            ProbeRequest.TlsHandshake(
                endpoint = SocketEndpoint("Dns.Google.", 853),
                serverName = "DNS.Google.",
            ),
            ProbeRequest.Http(
                url = URI("HTTPS://Example.TEST:443/a%2Fb?q=1"),
                method = HttpMethod.GET,
                expected = HttpExpectation(200..299),
            ),
            ProbeRequest.SystemDns(
                question = DnsQuestion("Example.TEST.", 28),
                expected = DnsExpectation(0, true),
            ),
            ProbeRequest.DirectDns(
                resolver = SocketEndpoint("DNS.Example.TEST.", 53),
                transport = DnsTransport.TCP,
                question = DnsQuestion("Example.TEST.", 1),
                expected = DnsExpectation(0, true),
            ),
            ProbeRequest.DnsOverHttps(
                resolver = URI("https://DNS.Example.TEST:443/dns-query"),
                question = DnsQuestion("Example.TEST.", 1),
                expected = DnsExpectation(0, true),
            ),
            ProbeRequest.DnsOverTls(
                resolver = SocketEndpoint("Dns.Google.", 853),
                serverName = "DNS.Google.",
                question = DnsQuestion("Example.TEST.", 1),
                expected = DnsExpectation(0, true),
            ),
            ProbeRequest.IcmpEcho(
                host = "Example.TEST.",
                packetCount = 4,
                minimumReplies = 3,
            ),
        )

        requests.forEach { request ->
            val networkKey = when (request) {
                is ProbeRequest.TcpConnect -> ProbeTargetKey.tcp(request.endpoint)
                is ProbeRequest.TlsHandshake ->
                    ProbeTargetKey.tls(request.endpoint, request.serverName)
                is ProbeRequest.Http -> ProbeTargetKey.http(request.url, request.method)
                is ProbeRequest.SystemDns -> ProbeTargetKey.systemDns(request.question)
                is ProbeRequest.DirectDns ->
                    ProbeTargetKey.directDns(request.transport, request.resolver, request.question)
                is ProbeRequest.DnsOverHttps ->
                    ProbeTargetKey.doh(request.resolver, request.question)
                is ProbeRequest.DnsOverTls ->
                    ProbeTargetKey.dot(request.resolver, request.serverName, request.question)
                is ProbeRequest.IcmpEcho ->
                    ProbeTargetKey.icmp(request.host, request.packetCount)
            }
            assertEquals(request.toString(), probeTargetKey(request), networkKey)
        }
    }

    @Test
    fun dnsKeysKeepResolverPortAndQuestionType() {
        assertEquals(
            "DNS_SYSTEM:example.test/28",
            ProbeTargetKey.systemDns(DnsQuestion("example.test", 28)),
        )
        assertEquals(
            "DNS_UDP:2001:db8::1:53/example.test/28",
            ProbeTargetKey.directDns(
                transport = DnsTransport.UDP,
                resolver = SocketEndpoint("2001:db8::1", 53),
                question = DnsQuestion("example.test", 28),
            ),
        )
        assertEquals(
            "DOH:https://dns.example.test/dns-query/example.test/1",
            ProbeTargetKey.doh(URI("https://dns.example.test:443/dns-query"), DnsQuestion("example.test", 1)),
        )
        assertEquals(
            "DOT:dns.example.test:853/localhost/example.test/1",
            ProbeTargetKey.dot(
                resolver = SocketEndpoint("dns.example.test", 853),
                serverName = "localhost",
                question = DnsQuestion("example.test", 1),
            ),
        )
    }
}
