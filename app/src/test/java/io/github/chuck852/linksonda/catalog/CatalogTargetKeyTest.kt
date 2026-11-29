package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTargetKeyTest {
    private val source = BuiltInCatalogExecutionSource

    @Test
    fun tcpKeyIsHostPortAndTlsKeyCarriesTheServerName() {
        assertEquals("TCP:8.8.8.8:53", key(tcp("8.8.8.8", 53)))
        assertEquals(
            "TLS:dns.google:853:dns.google",
            key(
                ProbeRequest.TlsHandshake(
                    endpoint = SocketEndpoint("dns.google", 853),
                    serverName = "DNS.Google.",
                ),
            ),
        )
        assertEquals(
            "TLS:dns.google:853",
            key(ProbeRequest.TlsHandshake(endpoint = SocketEndpoint("dns.google", 853))),
        )
    }

    @Test
    fun httpKeyUsesMethodAndNormalizedUrl() {
        assertEquals(
            "HTTPS:GET:https://example.com/",
            key(http("https://Example.COM:443", HttpMethod.GET)),
        )
        assertEquals(
            "HTTP:HEAD:http://example.com:8080/check?x=1",
            key(http("http://example.com:8080/check?x=1", HttpMethod.HEAD)),
        )
        assertEquals(
            "HTTPS:GET:https://example.com/path",
            key(http("https://example.com/path", HttpMethod.GET)),
        )
        assertEquals(
            "HTTP:GET:http://example.com/",
            key(http("http://example.com:80", HttpMethod.GET)),
        )
    }

    @Test
    fun dnsKeysUseSlashSeparatedQuestionAndType() {
        assertEquals(
            "DNS_SYSTEM:example.com/28",
            key(
                ProbeRequest.SystemDns(
                    question = DnsQuestion("example.com", 28),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertEquals(
            "DNS_UDP:8.8.8.8:53/example.com/1",
            key(directDns("8.8.8.8", 53, DnsTransport.UDP, "example.com", 1)),
        )
        assertEquals(
            "DNS_TCP:8.8.8.8:53/example.com/28",
            key(directDns("8.8.8.8", 53, DnsTransport.TCP, "example.com", 28)),
        )
        assertEquals(
            "DOH:https://dns.google/dns-query/example.com/1",
            key(
                ProbeRequest.DnsOverHttps(
                    resolver = URI("https://DNS.Google:443/dns-query"),
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
    }

    @Test
    fun dotKeyCarriesTheServerNameAndQuestion() {
        assertEquals(
            "DOT:dns.quad9.net:853/dns.quad9.net/example.com/1",
            key(
                ProbeRequest.DnsOverTls(
                    resolver = SocketEndpoint("dns.quad9.net", 853),
                    serverName = "dns.quad9.net",
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
    }

    @Test
    fun icmpKeyCarriesThePacketCount() {
        assertEquals(
            "ICMP:1.1.1.1:4",
            key(ProbeRequest.IcmpEcho(host = "1.1.1.1", packetCount = 4, minimumReplies = 3)),
        )
    }

    @Test
    fun ipv6HostsStayCanonicalAndUnambiguous() {
        assertEquals(
            "TCP:2606:4700:4700::1111:53",
            key(tcp("2606:4700:4700::1111", 53)),
        )
        assertEquals(
            "TLS:2606:4700:4700::1111:443:one.one.one.one",
            key(
                ProbeRequest.TlsHandshake(
                    endpoint = SocketEndpoint("2606:4700:4700::1111", 443),
                    serverName = "one.one.one.one",
                ),
            ),
        )
        assertEquals(
            "DNS_UDP:2606:4700:4700::1111:53/example.com/1",
            key(directDns("2606:4700:4700::1111", 53, DnsTransport.UDP, "example.com", 1)),
        )
        assertEquals(
            "DOT:2606:4700:4700::1111:853/one.one.one.one/example.com/1",
            key(
                ProbeRequest.DnsOverTls(
                    resolver = SocketEndpoint("2606:4700:4700::1111", 853),
                    serverName = "one.one.one.one",
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertEquals(
            "HTTPS:GET:https://[2606:4700:4700::1111]/",
            key(http("https://[2606:4700:4700::1111]/", HttpMethod.GET)),
        )
        assertEquals(
            "DOH:https://[2606:4700:4700::1111]/dns-query/example.com/1",
            key(
                ProbeRequest.DnsOverHttps(
                    resolver = URI("https://[2606:4700:4700::1111]/dns-query"),
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
            ),
        )
        assertEquals(
            "ICMP:2001:db8::1:3",
            key(ProbeRequest.IcmpEcho(host = "2001:db8::1", packetCount = 3, minimumReplies = 2)),
        )
    }

    @Test
    fun configAndAttemptFixturesShareEveryCanonicalKey() {
        data class Fixture(val request: ProbeRequest, val protocol: ProbeProtocol, val expected: String)

        val fixtures = listOf(
            Fixture(tcp("8.8.8.8", 53), ProbeProtocol.TCP, "TCP:8.8.8.8:53"),
            Fixture(
                ProbeRequest.TlsHandshake(
                    endpoint = SocketEndpoint("dns.google", 853),
                    serverName = "dns.google",
                ),
                ProbeProtocol.TLS,
                "TLS:dns.google:853:dns.google",
            ),
            Fixture(http("http://example.com/check", HttpMethod.GET), ProbeProtocol.HTTP, "HTTP:GET:http://example.com/check"),
            Fixture(http("https://example.com/check", HttpMethod.HEAD), ProbeProtocol.HTTPS, "HTTPS:HEAD:https://example.com/check"),
            Fixture(
                ProbeRequest.SystemDns(DnsQuestion("example.com", 1), DnsExpectation(0, true)),
                ProbeProtocol.DNS_SYSTEM,
                "DNS_SYSTEM:example.com/1",
            ),
            Fixture(
                directDns("8.8.8.8", 53, DnsTransport.UDP, "example.com", 1),
                ProbeProtocol.DNS_UDP,
                "DNS_UDP:8.8.8.8:53/example.com/1",
            ),
            Fixture(
                directDns("8.8.8.8", 53, DnsTransport.TCP, "example.com", 1),
                ProbeProtocol.DNS_TCP,
                "DNS_TCP:8.8.8.8:53/example.com/1",
            ),
            Fixture(
                ProbeRequest.DnsOverHttps(
                    resolver = URI("https://dns.google/dns-query"),
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
                ProbeProtocol.DOH,
                "DOH:https://dns.google/dns-query/example.com/1",
            ),
            Fixture(
                ProbeRequest.DnsOverTls(
                    resolver = SocketEndpoint("dns.google", 853),
                    serverName = "dns.google",
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
                ProbeProtocol.DOT,
                "DOT:dns.google:853/dns.google/example.com/1",
            ),
            Fixture(
                ProbeRequest.IcmpEcho(host = "1.1.1.1", packetCount = 4, minimumReplies = 3),
                ProbeProtocol.ICMP,
                "ICMP:1.1.1.1:4",
            ),
        )

        fixtures.forEach { fixture ->
            val config = ProbeConfig(
                id = ProbeId("fixture:${fixture.protocol}"),
                name = fixture.protocol.name,
                request = fixture.request,
                timeout = 5.seconds,
            )
            val attempt = ProbeAttempt(
                targetKey = fixture.expected,
                protocol = fixture.protocol,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "fixture.example",
                infrastructureKey = "fixture.example",
            )
            assertEquals(fixture.protocol.name, fixture.expected, probeTargetKey(config.request))
            assertEquals(fixture.protocol.name, fixture.expected, attempt.targetKey)
        }
    }

    @Test
    fun presetlessDisabledEntriesStillUseCanonicalShapes() {
        assertEquals(
            "DNS_UDP:94.140.14.14:53/example.com/1",
            requireNotNull(source.target("adguard-dns-udp")).targetKey,
        )
        assertEquals(
            "DOT:dns.adguard-dns.com:853/dns.adguard-dns.com/example.com/1",
            requireNotNull(source.target("adguard-dns-dot")).targetKey,
        )
        assertEquals(
            "DOH:https://dns.adguard-dns.com/dns-query/example.com/1",
            requireNotNull(source.target("adguard-dns-doh")).targetKey,
        )
        assertEquals(
            "DNS_UDP:dns.msftncsi.com:53/example.com/1",
            requireNotNull(source.target("microsoft-ncsi-dns")).targetKey,
        )
    }

    @Test
    fun everyCatalogConfigAndIdentityUsesTheSameCanonicalKey() {
        source.targets().filter { it.config != null }.forEach { target ->
            val config = requireNotNull(target.config)
            assertEquals(target.catalogId, probeTargetKey(config.request), target.targetKey)
            assertEquals(setOf(target.targetKey), target.identity.allowedTargets)
        }
    }

    @Test
    fun catalogPolicyAcceptsTheCanonicalKeyForEveryConfigTarget() {
        source.targets().filter { it.config != null }.forEach { target ->
            val host = addressHost(target.address)
            val protocol = ProbeProtocol.valueOf(target.protocol)
            val attempt = ProbeAttempt(
                targetKey = target.targetKey,
                protocol = protocol,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = host,
                infrastructureKey = host,
            )
            val identity = requireNotNull(source.policyFor(attempt)) {
                "no policy for ${target.catalogId}"
            }
            assertTrue(target.catalogId, target.targetKey in identity.allowedTargets)
            ProbeExecutionTarget(identity, protocol, target.targetKey)
        }
    }

    private fun key(request: ProbeRequest): String {
        val config = ProbeConfig(
            id = ProbeId("fixture"),
            name = "fixture",
            request = request,
            timeout = 5.seconds,
        )
        return probeTargetKey(config.request)
    }

    private fun tcp(host: String, port: Int) = ProbeRequest.TcpConnect(SocketEndpoint(host, port))

    private fun http(url: String, method: HttpMethod) = ProbeRequest.Http(
        url = URI(url),
        method = method,
        expected = HttpExpectation(200..299),
    )

    private fun directDns(
        host: String,
        port: Int,
        transport: DnsTransport,
        question: String,
        type: Int,
    ) = ProbeRequest.DirectDns(
        resolver = SocketEndpoint(host, port),
        transport = transport,
        question = DnsQuestion(question, type),
        expected = DnsExpectation(0, true),
    )

    private fun addressHost(address: String): String =
        if (address.startsWith("http://") || address.startsWith("https://")) {
            requireNotNull(URI(address).host)
        } else {
            address.substringBeforeLast(':')
        }
}
