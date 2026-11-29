package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeTargetKeyTest {
    @Test
    fun httpKeyKeepsMethodAndRawPathButNormalizesAuthority() {
        assertEquals(
            "HTTPS:GET https://example.test:8443/a%2Fb?q=1",
            ProbeTargetKey.http(URI("HTTPS://Example.TEST:8443/a%2Fb?q=1"), HttpMethod.GET),
        )
        assertEquals(
            "HTTP:HEAD http://example.test/",
            ProbeTargetKey.http(URI("http://example.test/"), HttpMethod.HEAD),
        )
    }

    @Test
    fun dnsAndSocketKeysKeepTheConcreteShape() {
        assertEquals(
            "DNS_UDP:[2001:db8::1]:53/example.test/28",
            ProbeTargetKey.directDns(
                transport = DnsTransport.UDP,
                resolver = SocketEndpoint("2001:db8::1", 53),
                question = DnsQuestion("example.test", 28),
            ),
        )
        assertEquals(
            "TLS:example.test:443",
            ProbeTargetKey.socket(ProbeProtocol.TLS, SocketEndpoint("example.test", 443)),
        )
        assertEquals("ICMP:example.test", ProbeTargetKey.icmp("example.test"))
    }
}
