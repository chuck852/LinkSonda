package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogProbeEndpointResolverTest {
    private val source = BuiltInCatalogExecutionSource
    private val resolver = CatalogProbeEndpointResolver()

    @Test
    fun mapsBuiltInPresetToItsCatalogGroupAndLimits() {
        val target = requireNotNull(source.target("google-public-dns-udp"))
        val endpoint = resolver.resolve(requireNotNull(target.config))

        assertEquals("DNS_UDP:8.8.8.8:53/example.com/1", endpoint.targetKey)
        assertEquals("8.8.8.8", endpoint.identity.endpointKey)
        assertEquals("8.8.8.8", endpoint.identity.infrastructureKey)
        assertEquals("google-public-dns", endpoint.identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, endpoint.identity.approval)
        assertEquals(target.limits, endpoint.identity.limits)
        assertEquals(
            setOf(ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP, ProbeProtocol.DOT, ProbeProtocol.DOH),
            endpoint.identity.allowedProtocols,
        )
        assertTrue(endpoint.targetKey in endpoint.identity.allowedTargets)
    }

    @Test
    fun everyExposedPresetResolvesToAnExecutableCatalogTarget() {
        val exposed = source.exposedTargets()
        assertEquals(11, exposed.size)
        exposed.forEach { target ->
            val endpoint = resolver.resolve(requireNotNull(target.config))
            val protocol = ProbeProtocol.valueOf(target.protocol)
            assertEquals(target.catalogId, target.admissionGroup, endpoint.identity.admissionGroup)
            assertTrue(target.catalogId, protocol in endpoint.identity.allowedProtocols)
            assertTrue(target.catalogId, endpoint.targetKey in endpoint.identity.allowedTargets)
            ProbeExecutionTarget(endpoint.identity, protocol, endpoint.targetKey)
        }
    }

    @Test
    fun copiesAndImportsKeepTheBuiltInCatalogGroup() {
        val preset = requireNotNull(source.target("yandex-dns-dot")?.config)
        val copy = ProbeConfig(
            id = ProbeId("user:draft-copy"),
            name = "My copy",
            request = preset.request,
            timeout = preset.timeout,
        )

        val endpoint = resolver.resolve(copy)
        assertEquals("yandex-dns", endpoint.identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, endpoint.identity.approval)
        assertEquals(
            setOf(ProbeProtocol.DOT, ProbeProtocol.DOH, ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP),
            endpoint.identity.allowedProtocols,
        )
    }

    @Test
    fun disabledHostResolvesToADisabledIdentity() {
        val config = httpConfig("custom:captive", "https://cp.cloudflare.com/", HttpMethod.GET)

        val endpoint = resolver.resolve(config)
        assertEquals("cp.cloudflare.com", endpoint.identity.endpointKey)
        assertEquals("cloudflare-captive-portal", endpoint.identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.DISABLED, endpoint.identity.approval)
        assertEquals("HTTPS:GET:https://cp.cloudflare.com/", endpoint.targetKey)
        assertTrue(endpoint.targetKey in endpoint.identity.allowedTargets)
    }

    @Test
    fun unknownHttpsTargetIsAUserManualOnlyGroup() {
        val config = httpConfig("custom:health", "https://status.example/health/check?region=eu", HttpMethod.GET)

        val endpoint = resolver.resolve(config)
        assertEquals("status.example", endpoint.identity.endpointKey)
        assertEquals("user:status.example", endpoint.identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, endpoint.identity.approval)
        assertEquals(ProbeEndpointLimits(), endpoint.identity.limits)
        assertEquals(
            "HTTPS:GET:https://status.example/health/check?region=eu",
            endpoint.targetKey,
        )
        assertEquals(setOf(ProbeProtocol.HTTPS), endpoint.identity.allowedProtocols)
        assertEquals(setOf(endpoint.targetKey), endpoint.identity.allowedTargets)
    }

    @Test
    fun httpMethodAndEffectivePortArePartOfTheTargetKey() {
        val get = resolver.resolve(httpConfig("custom:get", "https://example.test/resource", HttpMethod.GET))
        val head = resolver.resolve(httpConfig("custom:head", "https://example.test/resource", HttpMethod.HEAD))
        val explicitPort = resolver.resolve(
            httpConfig("custom:port", "https://example.test:443/resource", HttpMethod.GET),
        )

        assertEquals("HTTPS:GET:https://example.test/resource", get.targetKey)
        assertNotEquals(get.targetKey, head.targetKey)
        assertEquals(get.targetKey, explicitPort.targetKey)
    }

    @Test
    fun systemDnsConfigUsesTheSystemDnsPolicy() {
        val config = ProbeConfig(
            id = ProbeId("custom:system-dns"),
            name = "System DNS",
            request = ProbeRequest.SystemDns(
                question = DnsQuestion("example.com", 1),
                expected = DnsExpectation(0, true),
            ),
            timeout = 5.seconds,
        )

        val endpoint = resolver.resolve(config)
        assertEquals("example.com", endpoint.identity.endpointKey)
        assertEquals("system-dns", endpoint.identity.infrastructureKey)
        assertEquals("system-dns", endpoint.identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, endpoint.identity.approval)
        assertEquals(ProbeEndpointLimits(), endpoint.identity.limits)
        assertEquals("DNS_SYSTEM:example.com/1", endpoint.targetKey)
        assertEquals(setOf(ProbeProtocol.DNS_SYSTEM), endpoint.identity.allowedProtocols)
    }

    @Test
    fun ipAndIdnHostsAreNormalizedBeforeTheLookup() {
        val ipv6 = resolver.resolve(
            dnsConfig("custom:v6", SocketEndpoint("2606:4700:4700:0:0:0:0:1111", 53), DnsTransport.UDP),
        )
        assertEquals("2606:4700:4700::1111", ipv6.identity.endpointKey)
        assertEquals("cloudflare-1-1-1-1", ipv6.identity.admissionGroup)

        val idn = resolver.resolve(
            dnsConfig("custom:idn", SocketEndpoint("bücher.example", 53), DnsTransport.UDP),
        )
        assertEquals("xn--bcher-kva.example", idn.identity.endpointKey)
        assertEquals("user:xn--bcher-kva.example", idn.identity.admissionGroup)
    }

    @Test
    fun bracketedIpv6UrlHostIsNormalized() {
        val config = httpConfig(
            "custom:v6-url",
            "https://[2606:4700:4700:0:0:0:0:1111]/",
            HttpMethod.GET,
        )

        val endpoint = resolver.resolve(config)
        assertEquals("2606:4700:4700::1111", endpoint.identity.endpointKey)
        assertEquals("cloudflare-1-1-1-1", endpoint.identity.admissionGroup)
        assertTrue(endpoint.targetKey.contains("2606:4700:4700::1111"))
    }

    @Test
    fun knownHostOnAnotherPortOrProtocolIsNotAnExecutableTarget() {
        val otherPort = resolver.resolve(
            ProbeConfig(
                id = ProbeId("custom:port"),
                name = "Other port",
                request = ProbeRequest.DirectDns(
                    resolver = SocketEndpoint("8.8.8.8", 5353),
                    transport = DnsTransport.UDP,
                    question = DnsQuestion("example.com", 1),
                    expected = DnsExpectation(0, true),
                ),
                timeout = 5.seconds,
            ),
        )
        assertEquals("google-public-dns", otherPort.identity.admissionGroup)
        assertFalse(otherPort.targetKey in otherPort.identity.allowedTargets)
        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionTarget(otherPort.identity, ProbeProtocol.DNS_UDP, otherPort.targetKey)
        }

        val httpsToResolver = resolver.resolve(httpConfig("custom:https-resolver", "https://8.8.8.8/", HttpMethod.GET))
        assertThrows(IllegalArgumentException::class.java) {
            ProbeExecutionTarget(httpsToResolver.identity, ProbeProtocol.HTTPS, httpsToResolver.targetKey)
        }
    }

    @Test
    fun anOrdinaryDnsQuestionCanBeEditedAtTheSameQualifiedDestination() {
        val control = requireNotNull(source.target("google-public-dns-udp")?.config)
        val other = ProbeConfig(
            id = ProbeId("custom:question"),
            name = "Other question",
            request = ProbeRequest.DirectDns(
                resolver = SocketEndpoint("8.8.8.8", 53),
                transport = DnsTransport.UDP,
                question = DnsQuestion("example.org", 28),
                expected = DnsExpectation(0, true),
            ),
            timeout = control.timeout,
        )

        val controlEndpoint = resolver.resolve(control)
        val otherEndpoint = resolver.resolve(other)
        assertNotEquals(controlEndpoint.targetKey, otherEndpoint.targetKey)
        assertTrue(otherEndpoint.targetKey in otherEndpoint.identity.allowedTargets)
        assertEquals(controlEndpoint.identity.admissionGroup, otherEndpoint.identity.admissionGroup)
    }

    @Test
    fun operationClassDoesNotOpenAnotherDnsTypeLocalNamePathOrAlias() {
        val original = requireNotNull(source.target("google-public-dns-doh")?.config)
        val request = original.request as ProbeRequest.DnsOverHttps
        val edits = listOf(
            request.copy(question = DnsQuestion("example.org", 255)),
            request.copy(question = DnsQuestion("localhost", 1)),
            request.copy(question = DnsQuestion("host.local", 1)),
            request.copy(resolver = URI("https://dns.google/resolve"), question = DnsQuestion("example.org", 28)),
            request.copy(resolver = URI("https://dns.google:8443/dns-query")),
        )
        edits.forEach { edit ->
            val endpoint = resolver.resolve(original.update(request = edit))
            assertFalse(endpoint.targetKey, endpoint.targetKey in endpoint.identity.allowedTargets)
        }

        val direct = requireNotNull(source.target("google-public-dns-udp")?.config)
        val directRequest = direct.request as ProbeRequest.DirectDns
        val alias = resolver.resolve(direct.update(request = directRequest.copy(
            resolver = SocketEndpoint("8.8.4.4", 53),
            question = DnsQuestion("example.org", 28),
        )))
        assertFalse(alias.targetKey in alias.identity.allowedTargets)

        val quad9 = requireNotNull(source.target("quad9-dns-udp")?.config)
        val quad9Request = quad9.request as ProbeRequest.DirectDns
        val gated = resolver.resolve(quad9.update(request = quad9Request.copy(question = DnsQuestion("example.org", 28))))
        assertFalse(gated.targetKey in gated.identity.allowedTargets)
    }

    @Test
    fun dohStaysTypedAndNeverCarriesAnHttpMethod() {
        val preset = requireNotNull(source.target("cloudflare-dns-doh")?.config)
        assertTrue(preset.request is ProbeRequest.DnsOverHttps)

        val endpoint = resolver.resolve(preset)
        assertEquals("DOH:https://cloudflare-dns.com/dns-query/example.com/1", endpoint.targetKey)
        assertFalse(endpoint.targetKey.contains("POST"))
        assertTrue(ProbeProtocol.DOH in endpoint.identity.allowedProtocols)
    }

    @Test
    fun invalidHostsAreRejectedInsteadOfGuessed() {
        val config = ProbeConfig(
            id = ProbeId("custom:invalid"),
            name = "Invalid",
            request = ProbeRequest.DirectDns(
                resolver = SocketEndpoint("user@example.com", 53),
                transport = DnsTransport.UDP,
                question = DnsQuestion("example.com", 1),
                expected = DnsExpectation(0, true),
            ),
            timeout = 5.seconds,
        )

        assertThrows(IllegalArgumentException::class.java) { resolver.resolve(config) }
    }

    private fun httpConfig(id: String, url: String, method: HttpMethod) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.Http(
            url = URI(url),
            method = method,
            expected = HttpExpectation(200..299),
        ),
        timeout = 5.seconds,
    )

    private fun dnsConfig(id: String, resolver: SocketEndpoint, transport: DnsTransport) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.DirectDns(
            resolver = resolver,
            transport = transport,
            question = DnsQuestion("example.com", 1),
            expected = DnsExpectation(0, true),
        ),
        timeout = 5.seconds,
    )
}
