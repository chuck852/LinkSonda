package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.ProbeRequest.DirectDns
import io.github.chuck852.linksonda.domain.ProbeRequest.DnsOverHttps
import io.github.chuck852.linksonda.domain.ProbeRequest.DnsOverTls
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeRequest.Http
import io.github.chuck852.linksonda.domain.ProbeRequest.TlsHandshake
import io.github.chuck852.linksonda.domain.TlsVersion
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInCatalogTest {
    private val source: File by lazy {
        listOf(
            File("../docs/endpoints/catalog.json"),
            File("docs/endpoints/catalog.json"),
        ).firstOrNull(File::exists) ?: error("catalog source not found")
    }

    private val entries by lazy {
        Json.parseToJsonElement(source.readText()).jsonObject.getValue("entries").jsonArray
    }

    @Test
    fun matchesTheCatalogSource() {
        val document = Json.parseToJsonElement(source.readText()).jsonObject
        assertEquals(document.getValue("catalogVersion").jsonPrimitive.content, BuiltInCatalog.version)
        assertEquals(
            entries.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet(),
            BuiltInCatalog.targets.map { it.catalogId }.toSet(),
        )
        assertEquals(32, BuiltInCatalog.targets.size)

        entries.forEach { element ->
            val entry = element.jsonObject
            val id = entry.getValue("id").jsonPrimitive.content
            val target = BuiltInCatalog.targets.single { it.catalogId == id }
            assertEquals(entry.getValue("status").jsonPrimitive.content, target.approval.name)
            assertEquals(entry.getValue("admissionGroup").jsonPrimitive.content, target.admissionGroup)
            assertEquals(entry.getValue("protocol").jsonPrimitive.content, target.protocol)
            assertEquals(entry.getValue("address").jsonPrimitive.content, target.address)
            assertEquals(
                entry.getValue("dailyBudget").jsonPrimitive.int,
                target.limits.endpointDailyLimit,
            )
            assertEquals(
                entry.getValue("minIntervalSeconds").jsonPrimitive.intOrNull,
                target.limits.minimumInterval?.inWholeSeconds?.toInt(),
            )
            assertEquals(entry.getValue("regionGroup").jsonPrimitive.content, target.regionGroup)
            assertEquals(
                entry.getValue("expectedResponse").jsonPrimitive.content,
                target.expectedResponse,
            )
            assertEquals(
                entry["blockedRegions"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
                target.blockedRegions,
            )
            assertEquals(target.approval, target.identity.approval)
            assertEquals(target.limits, target.identity.limits)
            assertEquals(target.targetKey, target.identity.allowedTargets.single())
            assertEquals(target.protocol, target.identity.allowedProtocols.single().name)
            if (target.approval == ProbeEndpointApproval.DISABLED) {
                assertNull(target.config)
                assertFalse(target.exposed)
            } else {
                assertNotNull(target.config)
            }
        }
    }

    @Test
    fun exposesOnlyManualApprovedPresetsOutsideQuad9() {
        val exposed = BuiltInCatalog.targets.filter(CatalogTarget::exposed)
        assertEquals(13, exposed.size)
        assertTrue(exposed.all { it.approval == ProbeEndpointApproval.MANUAL_ONLY })
        assertTrue(exposed.none { it.blockedRegions.isNotEmpty() })
        assertTrue(exposed.none { it.catalogId.startsWith("quad9-") })
        assertEquals(
            setOf(
                "cloudflare-dns-udp",
                "cloudflare-dns-dot",
                "cloudflare-dns-doh",
                "opendns-udp",
                "opendns-doh",
                "google-public-dns-udp",
                "google-public-dns-dot",
                "google-public-dns-doh",
                "yandex-dns-udp",
                "yandex-dns-dot",
                "yandex-dns-doh",
                "selectel-speedtest-tls",
                "github-zen-https",
            ),
            exposed.map { it.catalogId }.toSet(),
        )
        assertFalse(BuiltInCatalog.targets.single { it.catalogId == "quad9-dns-udp" }.exposed)
    }

    @Test
    fun mapsManualDnsProtocolsToTypedRequests() {
        val udp = BuiltInCatalog.targets.single { it.catalogId == "cloudflare-dns-udp" }.config!!.request
        assertTrue(udp is DirectDns)
        udp as DirectDns
        assertEquals("1.1.1.1", udp.resolver.host)
        assertEquals(53, udp.resolver.port)
        assertEquals(DnsTransport.UDP, udp.transport)

        val doh = BuiltInCatalog.targets.single { it.catalogId == "cloudflare-dns-doh" }.config!!.request
        assertTrue(doh is DnsOverHttps)
        assertEquals("https://cloudflare-dns.com/dns-query", (doh as DnsOverHttps).resolver.toString())

        val dot = BuiltInCatalog.targets.single { it.catalogId == "cloudflare-dns-dot" }.config!!.request
        assertTrue(dot is DnsOverTls)
        dot as DnsOverTls
        assertEquals("one.one.one.one", dot.resolver.host)
        assertEquals(853, dot.resolver.port)
        assertEquals("one.one.one.one", dot.serverName)

        BuiltInCatalog.exposedTargets.filter { it.protocol in setOf("DNS_UDP", "DOT", "DOH") }.forEach { target ->
            val config = target.config ?: error("missing config for ${target.catalogId}")
            val host = target.address.substringBefore(':')
            when (target.protocol) {
                "DNS_UDP" -> {
                    val request = config.request as DirectDns
                    assertEquals(host, request.resolver.host)
                    assertEquals(53, request.resolver.port)
                    assertEquals(DnsTransport.UDP, request.transport)
                }
                "DOT" -> {
                    val request = config.request as DnsOverTls
                    assertEquals(host, request.resolver.host)
                    assertEquals(853, request.resolver.port)
                }
                "DOH" -> assertEquals(
                    target.address,
                    (config.request as DnsOverHttps).resolver.toString(),
                )
                else -> error("unexpected exposed protocol ${target.protocol}")
            }
        }
    }

    @Test
    fun webControlsUseDistinctManualGroupsAndExactLightweightContracts() {
        val tls = BuiltInCatalog.targets.single { it.catalogId == "selectel-speedtest-tls" }
        val https = BuiltInCatalog.targets.single { it.catalogId == "github-zen-https" }
        assertEquals("selectel-speedtest", tls.admissionGroup)
        assertEquals("github-rest-meta", https.admissionGroup)
        listOf(tls, https).forEach {
            assertEquals(ProbeEndpointApproval.MANUAL_ONLY, it.approval)
            assertEquals(4, it.limits.endpointDailyLimit)
            assertEquals(4, it.limits.groupDailyLimit)
            assertEquals(300L, it.limits.minimumInterval?.inWholeSeconds)
        }
        val handshake = tls.config!!.request as TlsHandshake
        assertEquals("speedtest.selectel.ru", handshake.endpoint.host)
        assertEquals(443, handshake.endpoint.port)
        assertEquals(handshake.endpoint.host, handshake.serverName)
        assertEquals(TlsVersion.TLS_1_2, handshake.minimumVersion)
        val request = https.config!!.request as Http
        assertEquals("https://api.github.com/zen", request.url.toString())
        assertEquals(HttpMethod.GET, request.method)
        assertEquals(200..200, request.expected.status)
        assertNull(request.expected.bodyMarker)
    }

    @Test
    fun keepsGroupBudgetAndAdmissionGroupInTheSource() {
        val cloudflare = BuiltInCatalog.targets.single { it.catalogId == "cloudflare-dns-udp" }
        assertEquals("cloudflare-1-1-1-1", cloudflare.admissionGroup)
        assertEquals(288, cloudflare.limits.groupDailyLimit)
        assertEquals(300L, cloudflare.limits.minimumInterval?.inWholeSeconds)

        val yandex = BuiltInCatalog.targets.single { it.catalogId == "yandex-dns-udp" }
        assertEquals("yandex-dns", yandex.admissionGroup)
        assertEquals(12, yandex.limits.groupDailyLimit)
        assertEquals("RU", yandex.regionGroup)
    }
}
