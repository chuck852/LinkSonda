package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.normalizeHost
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogExecutionSourceTest {
    private val source = BuiltInCatalogExecutionSource

    /** The alias table from the frozen #23 contract; every group must resolve exactly these hosts. */
    private val aliasesByGroup = mapOf(
        "cloudflare-1-1-1-1" to listOf(
            "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001",
            "cloudflare-dns.com", "one.one.one.one",
        ),
        "cloudflare-captive-portal" to listOf("cp.cloudflare.com"),
        "quad9" to listOf("9.9.9.9", "9.9.9.10", "dns.quad9.net"),
        "google-public-dns" to listOf(
            "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844", "dns.google",
        ),
        "opendns" to listOf("208.67.222.222", "dns.opendns.com", "doh.opendns.com"),
        "yandex-dns" to listOf(
            "77.88.8.8", "77.88.8.1", "2a02:6b8::feed:0ff", "2a02:6b8:0:1::feed:0ff",
            "common.dot.dns.yandex.net",
        ),
        "adguard-dns" to listOf("94.140.14.14", "94.140.14.140", "94.140.14.141", "dns.adguard-dns.com"),
        "android-system-validation" to listOf("connectivitycheck.gstatic.com", "www.google.com"),
        "microsoft-ncsi" to listOf("www.msftconnecttest.com", "www.msftncsi.com", "dns.msftncsi.com"),
        "selectel-speedtest" to listOf("speedtest.selectel.ru"),
        "github-rest-meta" to listOf("api.github.com"),
        "ru-web-controls" to listOf(
            "ya.ru", "vk.com", "mail.ru", "gosuslugi.ru", "www.gosuslugi.ru", "ria.ru", "rt.ru", "sber.ru",
        ),
    )

    @Test
    fun hostPolicyCoversEveryContractAliasOncePerGroup() {
        val expected = aliasesByGroup.mapValues { (_, hosts) ->
            hosts.map { requireNotNull(normalizeHost(it)) { "invalid contract alias $it" } }.toSet()
        }
        val actual = source.hostPolicies.entries.groupBy(
            keySelector = { it.value.admissionGroup },
            valueTransform = { it.key },
        ).mapValues { (_, hosts) -> hosts.toSet() }
        assertEquals(expected, actual)
        assertEquals(
            aliasesByGroup.values.sumOf(List<String>::size),
            source.hostPolicies.size,
        )
    }

    @Test
    fun everyCatalogAddressHostIsInThePolicyMap() {
        source.targets().forEach { target ->
            val host = when {
                target.address.startsWith("http://") || target.address.startsWith("https://") ->
                    URI(target.address).host
                else -> target.address.substringBeforeLast(':')
            }
            assertTrue(
                "${target.catalogId} host $host is missing",
                source.hostPolicies.containsKey(normalizeHost(host)),
            )
        }
    }

    @Test
    fun everyCatalogEntryResolvesToItsOwnGroup() {
        source.targets().forEach { target ->
            val host = when {
                target.address.startsWith("http://") || target.address.startsWith("https://") ->
                    URI(target.address).host
                else -> target.address.substringBeforeLast(':')
            }
            val identity = requireNotNull(
                source.policyFor(
                    attempt(host, host, ProbeProtocol.valueOf(target.protocol)),
                ),
            ) { "no policy for ${target.catalogId}" }
            assertEquals(target.admissionGroup, identity.admissionGroup)
            assertEquals(target.approval, identity.approval)
            assertEquals(target.limits, identity.limits)
        }
    }

    @Test
    fun everyAliasOfOneGroupSharesGroupApprovalAndLimits() {
        val entriesByGroup = source.targets().groupBy { it.admissionGroup }
        source.hostPolicies.values.groupBy { it.admissionGroup }.forEach { (group, identities) ->
            val entries = requireNotNull(entriesByGroup[group])
            val approvals = identities.map { it.approval }.toSet()
            val limits = identities.map { it.limits }.toSet()
            assertEquals(setOf(entries.first().approval), approvals)
            assertEquals(setOf(entries.first().limits), limits)
            assertEquals(identities.first().allowedProtocols, identities.flatMap { it.allowedProtocols }.toSet())
            assertEquals(identities.first().allowedTargets, identities.flatMap { it.allowedTargets }.toSet())
        }
    }

    @Test
    fun disabledAndUnverifiedTargetsAreNeverExposedOrRunnable() {
        assertTrue(source.targets().none { it.approval == ProbeEndpointApproval.UNVERIFIED })
        assertTrue(source.targets().none { it.approval == ProbeEndpointApproval.BACKGROUND_APPROVED })
        source.targets()
            .filter { it.approval == ProbeEndpointApproval.DISABLED }
            .forEach { target ->
                assertFalse(target.catalogId, target.exposed)
                assertNull(target.catalogId, target.config)
                assertEquals(target.catalogId, 0, target.limits.endpointDailyLimit)
                assertEquals(target.catalogId, 0, target.limits.groupDailyLimit)
            }
        source.exposedTargets().forEach { target ->
            assertTrue(target.catalogId, target.exposed)
            assertTrue(target.catalogId, target.config != null)
            assertEquals(ProbeEndpointApproval.MANUAL_ONLY, target.approval)
        }
        assertEquals(13, source.exposedTargets().size)
    }

    @Test
    fun qualifiedWebHostsCannotUseAnotherOperationAsAUserTarget() {
        val github = requireNotNull(
            source.policyFor(attempt("api.github.com", "api.github.com", ProbeProtocol.HTTPS, "HTTPS:GET:https://api.github.com/zen")),
        )
        assertEquals(setOf("HTTPS:GET:https://api.github.com/zen"), github.allowedTargets)
        val otherGithub = requireNotNull(
            source.policyFor(attempt("api.github.com", "api.github.com", ProbeProtocol.HTTPS, "HTTPS:GET:https://api.github.com/meta")),
        )
        assertEquals(github, otherGithub)
        val selectel = requireNotNull(
            source.policyFor(attempt("speedtest.selectel.ru", "speedtest.selectel.ru", ProbeProtocol.HTTPS, "HTTPS:GET:https://speedtest.selectel.ru/10MB")),
        )
        assertEquals(setOf(ProbeProtocol.TLS), selectel.allowedProtocols)
        assertEquals("selectel-speedtest", selectel.admissionGroup)
    }

    @Test
    fun quad9StaysUnexposedUntilTheRegionGateExists() {
        val quad9 = source.targets().filter { it.admissionGroup == "quad9" }
        assertEquals(3, quad9.size)
        quad9.forEach { target ->
            assertFalse(target.exposed)
            assertEquals(setOf("FR"), target.blockedRegions)
        }
        assertTrue(source.exposedTargets().none { it.catalogId.startsWith("quad9-") })
    }

    @Test
    fun unknownHostBecomesAUserManualOnlyGroup() {
        val attempt = attempt("status.example", "status.example", ProbeProtocol.HTTPS)
        val identity = requireNotNull(source.policyFor(attempt))
        assertEquals("status.example", identity.endpointKey)
        assertEquals("status.example", identity.infrastructureKey)
        assertEquals("user:status.example", identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, identity.approval)
        assertEquals(setOf(ProbeProtocol.HTTPS), identity.allowedProtocols)
        assertEquals(setOf(attempt.targetKey), identity.allowedTargets)
        assertEquals(ProbeEndpointLimits(), identity.limits)
    }

    @Test
    fun systemDnsHasItsOwnGroupAndNeverInheritsSitePolicy() {
        val attempt = attempt(
            endpoint = "ya.ru",
            infrastructure = "system-dns",
            protocol = ProbeProtocol.DNS_SYSTEM,
            targetKey = "DNS_SYSTEM:ya.ru/1",
        )
        val identity = requireNotNull(source.policyFor(attempt))
        assertEquals("ya.ru", identity.endpointKey)
        assertEquals("system-dns", identity.infrastructureKey)
        assertEquals("system-dns", identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, identity.approval)
        assertEquals(ProbeEndpointLimits(), identity.limits)
    }

    @Test
    fun dnsPolicyBelongsToTheResolverNotTheQuestionName() {
        val attempt = attempt(
            endpoint = "ya.ru",
            infrastructure = "8.8.8.8",
            protocol = ProbeProtocol.DNS_UDP,
        )
        val identity = requireNotNull(source.policyFor(attempt))
        assertEquals("8.8.8.8", identity.endpointKey)
        assertEquals("google-public-dns", identity.admissionGroup)
    }

    @Test
    fun policyKeysAreNormalizedHosts() {
        val identity = requireNotNull(
            source.policyFor(attempt("DNS.Google.", "DNS.Google.", ProbeProtocol.DOT)),
        )
        assertEquals("dns.google", identity.endpointKey)
        assertEquals("google-public-dns", identity.admissionGroup)

        listOf("bad/host", "user@host", "http://host", "foo..bar").forEach { invalid ->
            assertNull(invalid, source.policyFor(attempt(invalid, invalid, ProbeProtocol.HTTPS)))
        }
    }

    @Test
    fun groupIdentitiesKeepExactCatalogProtocolsAndTargets() {
        val identity = requireNotNull(source.policyFor(attempt("8.8.8.8", "8.8.8.8", ProbeProtocol.DNS_UDP)))
        assertEquals(
            setOf(ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP, ProbeProtocol.DOT, ProbeProtocol.DOH),
            identity.allowedProtocols,
        )
        assertTrue(identity.allowedTargets.contains("DNS_UDP:8.8.8.8:53/example.com/1"))
        assertFalse(identity.allowedProtocols.contains(ProbeProtocol.HTTPS))
    }

    @Test
    fun dnsGroupsAllowTheCanonicalTcpFallbackTarget() {
        val udpEntries = source.targets().mapNotNull { target ->
            val request = target.config?.request as? ProbeRequest.DirectDns
            if (request?.transport == DnsTransport.UDP) target to request else null
        }
        assertTrue(udpEntries.isNotEmpty())

        udpEntries.forEach { (target, request) ->
            val host = requireNotNull(normalizeHost(target.address.substringBeforeLast(':')))
            val identity = requireNotNull(
                source.policyFor(attempt(host, host, ProbeProtocol.DNS_UDP, target.targetKey)),
            ) { "no policy for ${target.catalogId}" }
            val tcpKey = probeTargetKey(request.copy(transport = DnsTransport.TCP))
            assertTrue(target.catalogId, ProbeProtocol.DNS_TCP in identity.allowedProtocols)
            assertTrue(target.catalogId, tcpKey in identity.allowedTargets)
            ProbeExecutionTarget(identity, ProbeProtocol.DNS_TCP, tcpKey)
        }
    }

    @Test
    fun catalogTargetKeyWithAnUnknownHostIsFailClosed() {
        val target = requireNotNull(source.target("google-public-dns-dot"))
        val spoofed = ProbeAttempt(
            targetKey = target.targetKey,
            protocol = ProbeProtocol.DOT,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = "unknown.example",
            infrastructureKey = "unknown.example",
        )
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            source.policyFor(spoofed)
        }
    }

    @Test
    fun isUsableAsTheSharedPolicyIndex() {
        val index: ProbeEndpointPolicyIndex = source
        val attempt = attempt("8.8.4.4", "8.8.4.4", ProbeProtocol.DNS_UDP)
        assertEquals(source.policyFor(attempt), index.resolve(attempt))
    }

    private fun attempt(
        endpoint: String,
        infrastructure: String,
        protocol: ProbeProtocol,
        targetKey: String = endpoint,
    ) = ProbeAttempt(
        targetKey = targetKey,
        protocol = protocol,
        role = ProbeAttemptRole.PRIMARY,
        endpointKey = endpoint,
        infrastructureKey = infrastructure,
    )
}
