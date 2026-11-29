package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpMethod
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
