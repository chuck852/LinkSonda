package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ProbeRunnerRegistryTest {
    private val socket = SocketProbeRunner()
    private val dns = DnsProbeRunner()
    private val http = HttpProbeRunner()
    private val secureDns = SecureDnsProbeRunner()
    private val icmp = IcmpProbeRunner()

    private val registry = ProbeRunnerRegistry(
        mapOf(
            ProbeRequest.TcpConnect::class to socket,
            ProbeRequest.TlsHandshake::class to socket,
            ProbeRequest.SystemDns::class to dns,
            ProbeRequest.DirectDns::class to dns,
            ProbeRequest.Http::class to http,
            ProbeRequest.DnsOverHttps::class to secureDns,
            ProbeRequest.DnsOverTls::class to secureDns,
            ProbeRequest.IcmpEcho::class to icmp,
        ),
    )

    @Test
    fun everyRequestFamilyMapsToItsRunner() {
        assertSame(socket, registry.runnerFor(ProbeRequest.TcpConnect(SocketEndpoint("example.test", 443))))
        assertSame(
            socket,
            registry.runnerFor(ProbeRequest.TlsHandshake(SocketEndpoint("example.test", 443), "example.test")),
        )
        assertSame(
            dns,
            registry.runnerFor(
                ProbeRequest.SystemDns(DnsQuestion("example.test", 1), DnsExpectation(0, true)),
            ),
        )
        assertSame(
            dns,
            registry.runnerFor(
                ProbeRequest.DirectDns(
                    resolver = SocketEndpoint("127.0.0.1", 53),
                    transport = DnsTransport.UDP,
                    question = DnsQuestion("example.test", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertSame(
            http,
            registry.runnerFor(
                ProbeRequest.Http(URI("https://example.test/"), HttpMethod.GET, HttpExpectation(200..299)),
            ),
        )
        assertSame(
            secureDns,
            registry.runnerFor(
                ProbeRequest.DnsOverHttps(
                    resolver = URI("https://example.test/dns-query"),
                    question = DnsQuestion("example.test", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertSame(
            secureDns,
            registry.runnerFor(
                ProbeRequest.DnsOverTls(
                    resolver = SocketEndpoint("example.test", 853),
                    serverName = "example.test",
                    question = DnsQuestion("example.test", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertSame(
            icmp,
            registry.runnerFor(ProbeRequest.IcmpEcho("example.test", packetCount = 1, minimumReplies = 1)),
        )
    }

    @Test
    fun missingFamilyMapsToNull() {
        val empty = ProbeRunnerRegistry(emptyMap())

        assertNull(empty.runnerFor(ProbeRequest.IcmpEcho("example.test", packetCount = 1, minimumReplies = 1)))
        assertNull(empty.runnerFor(ProbeRequest.TcpConnect(SocketEndpoint("example.test", 443))))
    }

    @Test
    fun requestProtocolMatchesTheAttemptFamily() {
        assertEquals(
            ProbeProtocol.HTTPS,
            ProbeRequest.Http(URI("https://example.test/"), HttpMethod.GET, HttpExpectation(200..299)).protocol(),
        )
        assertEquals(
            ProbeProtocol.HTTP,
            ProbeRequest.Http(URI("http://example.test/"), HttpMethod.GET, HttpExpectation(200..299)).protocol(),
        )
        assertEquals(
            ProbeProtocol.DNS_TCP,
            ProbeRequest.DirectDns(
                resolver = SocketEndpoint("127.0.0.1", 53),
                transport = DnsTransport.TCP,
                question = DnsQuestion("example.test", 1),
                expected = DnsExpectation(0, true),
            ).protocol(),
        )
        assertEquals(
            ProbeProtocol.DNS_SYSTEM,
            ProbeRequest.SystemDns(DnsQuestion("example.test", 1), DnsExpectation(0, true)).protocol(),
        )
        assertEquals(
            ProbeProtocol.ICMP,
            ProbeRequest.IcmpEcho("example.test", packetCount = 1, minimumReplies = 1).protocol(),
        )
    }
}
