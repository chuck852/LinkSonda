package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.normalizeHost
import java.net.URI

internal const val SYSTEM_DNS = "system-dns"

/**
 * The single typed catalog-to-execution source. #22 presets/UI and #23 admission read the same
 * targets and host policy; `catalog.json` prose is never parsed into a request or expectation.
 */
interface CatalogExecutionSource : ProbeEndpointPolicyIndex {
    val catalogVersion: String

    fun targets(): List<CatalogTarget>

    fun exposedTargets(): List<CatalogTarget> = targets().filter(CatalogTarget::exposed)

    fun target(catalogId: String): CatalogTarget?

    /** Exact host/IP policy for the initial endpoint and every redirect/bootstrap/address hop. */
    fun policyFor(attempt: ProbeAttempt): ProbeEndpointIdentity?

    override fun resolve(attempt: ProbeAttempt): ProbeEndpointIdentity? = policyFor(attempt)
}

object BuiltInCatalogExecutionSource : CatalogExecutionSource {
    override val catalogVersion: String get() = BuiltInCatalog.version

    override fun targets(): List<CatalogTarget> = BuiltInCatalog.targets

    override fun target(catalogId: String): CatalogTarget? =
        BuiltInCatalog.targets.firstOrNull { it.catalogId == catalogId }

    internal val hostPolicies: Map<String, ProbeEndpointIdentity> by lazy { buildHostPolicies() }

    private val catalogTargetKeys: Set<String> by lazy {
        BuiltInCatalog.targets.mapTo(mutableSetOf(), CatalogTarget::targetKey)
    }

    private val knownAliasHosts: Set<String> by lazy {
        catalogAliases.values.flatMapTo(mutableSetOf()) { hosts ->
            hosts.mapNotNull(::normalizeHost)
        }
    }

    override fun policyFor(attempt: ProbeAttempt): ProbeEndpointIdentity? {
        val endpoint = normalizeHost(attempt.endpointKey)
        if (attempt.infrastructureKey == SYSTEM_DNS) {
            return endpoint?.let { systemDnsIdentity(it, attempt) }
        }
        val infrastructure = normalizeHost(attempt.infrastructureKey)
        val host = when (attempt.protocol) {
            ProbeProtocol.DNS_UDP,
            ProbeProtocol.DNS_TCP,
            ProbeProtocol.DOH,
            ProbeProtocol.DOT,
            -> infrastructure ?: endpoint
            else -> endpoint
        } ?: return null
        hostPolicies[host]?.let { identity ->
            return if (isPublicDnsOperation(identity, attempt.protocol, attempt.targetKey)) {
                identity.copy(allowedTargets = identity.allowedTargets + attempt.targetKey)
            } else {
                identity
            }
        }
        // A catalog target or alias with no matching policy entry is a consistency failure,
        // never a user-owned manual endpoint. Throwing keeps the controller fail-closed.
        check(host !in knownAliasHosts && attempt.targetKey !in catalogTargetKeys) {
            "Catalog host $host has no policy entry for ${attempt.targetKey}"
        }
        return userIdentity(host, attempt)
    }

    /** The DNS question is editable only at the qualified destination, port, URL and TLS name. */
    internal fun isPublicDnsOperation(
        identity: ProbeEndpointIdentity,
        protocol: ProbeProtocol,
        targetKey: String,
    ): Boolean {
        if (identity.approval != ProbeEndpointApproval.MANUAL_ONLY) return false
        val recordType = targetKey.substringAfterLast('/', "")
        val name = targetKey.substringBeforeLast('/').substringAfterLast('/', "")
        if (recordType !in setOf("1", "28") || !isOrdinaryDnsName(name)) return false
        val destination = targetKey.substringBeforeLast('/').substringBeforeLast('/')
        return publicDnsDestinations.any { contract ->
            contract.group == identity.admissionGroup && contract.host == identity.endpointKey &&
                contract.protocol == protocol && contract.destination == destination
        }
    }

    private val publicDnsDestinations: List<PublicDnsDestination> by lazy {
        buildList {
            BuiltInCatalog.exposedTargets.forEach { target ->
                val request = requireNotNull(target.config).request
                val host = requireNotNull(normalizeHost(catalogTargetHost(target.address)))
                val protocol = ProbeProtocol.valueOf(target.protocol)
                if (protocol !in setOf(ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP, ProbeProtocol.DOH, ProbeProtocol.DOT)) {
                    return@forEach
                }
                fun addDestination(protocol: ProbeProtocol, key: String) {
                    val destination = key.substringBeforeLast('/').substringBeforeLast('/')
                    add(PublicDnsDestination(target.admissionGroup, host, protocol, destination))
                }
                addDestination(protocol, target.targetKey)
                if (request is ProbeRequest.DirectDns && request.transport == DnsTransport.UDP) {
                    addDestination(ProbeProtocol.DNS_TCP, probeTargetKey(request.copy(transport = DnsTransport.TCP)))
                }
            }
        }
    }

    private fun buildHostPolicies(): Map<String, ProbeEndpointIdentity> {
        val entriesByGroup = BuiltInCatalog.targets.groupBy(CatalogTarget::admissionGroup)
        require(entriesByGroup.keys == catalogAliases.keys) {
            "Alias table and catalog groups differ: " +
                "missing=${entriesByGroup.keys - catalogAliases.keys} " +
                "unknown=${catalogAliases.keys - entriesByGroup.keys}"
        }
        val policies = LinkedHashMap<String, ProbeEndpointIdentity>()
        catalogAliases.forEach { (group, hosts) ->
            val entries = entriesByGroup.getValue(group)
            val first = entries.first()
            require(entries.all { it.approval == first.approval && it.limits == first.limits }) {
                "Catalog group $group mixes approvals or limits"
            }
            val protocols = entries.flatMapTo(mutableSetOf()) { it.identity.allowedProtocols }
            val targets = entries.flatMapTo(mutableSetOf()) { it.identity.allowedTargets }
            entries.forEach { entry ->
                val request = entry.config?.request
                if (request is ProbeRequest.DirectDns && request.transport == DnsTransport.UDP) {
                    protocols += ProbeProtocol.DNS_TCP
                    targets += probeTargetKey(request.copy(transport = DnsTransport.TCP))
                }
            }
            hosts.forEach { rawHost ->
                val host = requireNotNull(normalizeHost(rawHost)) { "Catalog alias is not a host: $rawHost" }
                require(host !in policies) { "Duplicate catalog host: $host" }
                policies[host] = ProbeEndpointIdentity(
                    endpointKey = host,
                    infrastructureKey = host,
                    admissionGroup = group,
                    approval = first.approval,
                    allowedProtocols = protocols,
                    allowedTargets = targets,
                    limits = first.limits,
                )
            }
        }
        val missingTargetHosts = BuiltInCatalog.targets
            .mapNotNull { target -> normalizeHost(catalogTargetHost(target.address)) }
            .filterNot(policies::containsKey)
            .distinct()
        require(missingTargetHosts.isEmpty()) {
            "Catalog target hosts are missing from the policy map: $missingTargetHosts"
        }
        return policies.toMap()
    }
}

private data class PublicDnsDestination(
    val group: String,
    val host: String,
    val protocol: ProbeProtocol,
    val destination: String,
)

private fun isOrdinaryDnsName(name: String): Boolean {
    if (name.length !in 3..253 || normalizeHost(name) != name) return false
    val labels = name.split('.')
    val suffix = labels.last()
    return labels.size > 1 && suffix.any { it in 'a'..'z' } && suffix !in localDnsSuffixes &&
        labels.all { label ->
            label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        }
}

private val localDnsSuffixes = setOf("localhost", "local", "internal", "home", "lan", "arpa", "test", "invalid", "onion", "example")

private fun catalogTargetHost(address: String): String =
    if (address.startsWith("http://") || address.startsWith("https://")) {
        requireNotNull(URI(address).host) { "Catalog address has no host: $address" }
    } else {
        address.substringBeforeLast(':')
    }

private fun systemDnsIdentity(host: String, attempt: ProbeAttempt): ProbeEndpointIdentity =
    ProbeEndpointIdentity(
        endpointKey = host,
        infrastructureKey = SYSTEM_DNS,
        admissionGroup = SYSTEM_DNS,
        approval = ProbeEndpointApproval.MANUAL_ONLY,
        allowedProtocols = setOf(ProbeProtocol.DNS_SYSTEM),
        allowedTargets = setOf(attempt.targetKey),
        limits = ProbeEndpointLimits(),
    )

private fun userIdentity(host: String, attempt: ProbeAttempt): ProbeEndpointIdentity {
    val infrastructure = normalizeHost(attempt.infrastructureKey) ?: host
    return ProbeEndpointIdentity(
        endpointKey = host,
        infrastructureKey = infrastructure,
        admissionGroup = "user:$host",
        approval = ProbeEndpointApproval.MANUAL_ONLY,
        allowedProtocols = setOf(attempt.protocol),
        allowedTargets = setOf(attempt.targetKey),
        limits = ProbeEndpointLimits(),
    )
}

/** Contract alias groups; hosts are normalized when the policy map is built. */
private val catalogAliases: Map<String, Set<String>> = mapOf(
    "cloudflare-1-1-1-1" to setOf(
        "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001",
        "cloudflare-dns.com", "one.one.one.one",
    ),
    "cloudflare-captive-portal" to setOf("cp.cloudflare.com"),
    "quad9" to setOf("9.9.9.9", "9.9.9.10", "dns.quad9.net"),
    "google-public-dns" to setOf(
        "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844", "dns.google",
    ),
    "opendns" to setOf("208.67.222.222", "dns.opendns.com", "doh.opendns.com"),
    "yandex-dns" to setOf(
        "77.88.8.8", "77.88.8.1", "2a02:6b8::feed:0ff", "2a02:6b8:0:1::feed:0ff",
        "common.dot.dns.yandex.net",
    ),
    "adguard-dns" to setOf("94.140.14.14", "94.140.14.140", "94.140.14.141", "dns.adguard-dns.com"),
    "android-system-validation" to setOf("connectivitycheck.gstatic.com", "www.google.com"),
    "microsoft-ncsi" to setOf("www.msftconnecttest.com", "www.msftncsi.com", "dns.msftncsi.com"),
    BuiltInCatalog.SELECTEL_SPEEDTEST_GROUP to setOf("speedtest.selectel.ru"),
    BuiltInCatalog.GITHUB_REST_META_GROUP to setOf("api.github.com"),
    "ru-web-controls" to setOf(
        "ya.ru", "vk.com", "mail.ru", "gosuslugi.ru", "www.gosuslugi.ru", "ria.ru", "rt.ru", "sber.ru",
    ),
)
