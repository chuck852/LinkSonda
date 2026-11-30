package io.github.chuck852.linksonda.domain

import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class ProbeExecutionOutcome(
    val result: ProbeResult,
    val network: NetworkSnapshot?,
    val networkSessionId: String? = null,
) {
    val key: ProbeKey get() = result.context.probe

    init {
        val contextNetwork = result.context.networkId
        require((contextNetwork == null) == (network == null)) {
            "A result and its network snapshot must both be present or both be absent"
        }
        require(network == null || network.id == contextNetwork) {
            "Result and network snapshot must describe the same network"
        }
        require(networkSessionId == null || network != null)
        if (result is ProbeResult.Skipped && network == null) {
            require(result.reason in setOf(SkipReason.UNSUPPORTED, SkipReason.NO_NETWORK, SkipReason.CANCELLED)) {
                "Only pre-network skips and cancellation may omit the snapshot"
            }
        }
    }
}

class ProbeContractViolation(message: String) : IllegalStateException(message)

interface NetworkSnapshotProvider {
    val current: StateFlow<NetworkSnapshot?>

    /** Refreshes [current] and returns the captured snapshot. */
    suspend fun capture(): NetworkSnapshot?
}

fun interface ProbeExecutionGateway {
    /** No default mode: every caller states MANUAL or BACKGROUND explicitly. */
    suspend fun execute(config: ProbeConfig, mode: ProbeMode): ProbeExecutionOutcome
}

enum class ProbeEndpointApproval {
    MANUAL_ONLY,
    BACKGROUND_APPROVED,
    UNVERIFIED,
    DISABLED,
}

data class ProbeEndpointLimits(
    val minimumInterval: Duration? = null,
    val endpointDailyLimit: Int? = null,
    val groupDailyLimit: Int? = null,
) {
    init {
        require(minimumInterval == null || minimumInterval > Duration.ZERO)
        require(endpointDailyLimit == null || endpointDailyLimit >= 0)
        require(groupDailyLimit == null || groupDailyLimit >= 0)
    }
}

/**
 * Returns one canonical host key without DNS resolution. Hostnames are IDN ASCII,
 * lower-case and dotless at the end; IPv4 and IPv6 use one canonical numeric form.
 */
internal fun normalizeHost(value: String): String? {
    if (value.isBlank() || value != value.trim()) return null
    if (value.contains("://") || value.contains('/') || value.contains('@')) return null
    if (value.any(Char::isWhitespace)) return null
    val withoutRootDot = value.removeSuffix(".")
    if (withoutRootDot.isEmpty()) return null
    return when {
        withoutRootDot.contains(':') -> normalizeIpv6(withoutRootDot)
        withoutRootDot.all { it.isDigit() || it == '.' } -> normalizeIpv4(withoutRootDot)
        else -> normalizeDnsName(withoutRootDot)
    }
}

private fun normalizeIpv4(value: String): String? {
    val labels = value.split('.')
    if (labels.size != 4) return null
    val octets = labels.map { label ->
        if (label.isEmpty() || label.length > 3) return null
        if (label.length > 1 && label.startsWith('0')) return null
        label.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
    }
    return octets.joinToString(".")
}

private fun normalizeIpv6(value: String): String? {
    if (value.contains('.')) return null
    val first = value.indexOf("::")
    if (first >= 0 && first != value.lastIndexOf("::")) return null
    val head = if (first >= 0) value.substring(0, first) else value
    val tail = if (first >= 0) value.substring(first + 2) else ""
    fun groups(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        return part.split(':').map { group ->
            if (group.isEmpty() || group.length > 4) return null
            if (!group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            group.toInt(16)
        }
    }
    val headGroups = groups(head) ?: return null
    val tailGroups = groups(tail) ?: return null
    val count = headGroups.size + tailGroups.size
    if (first >= 0) {
        if (count >= 8) return null
    } else if (count != 8) {
        return null
    }
    val words = IntArray(8)
    headGroups.forEachIndexed { index, word -> words[index] = word }
    tailGroups.forEachIndexed { index, word -> words[8 - tailGroups.size + index] = word }
    val bestStart = (0 until 8).maxByOrNull { start ->
        var end = start
        while (end < 8 && words[end] == 0) end++
        end - start
    } ?: 0
    var bestLength = 0
    while (bestStart + bestLength < 8 && words[bestStart + bestLength] == 0) bestLength++
    if (bestLength < 2) {
        return words.joinToString(":") { it.toString(16) }
    }
    val before = words.take(bestStart).joinToString(":") { it.toString(16) }
    val after = words.drop(bestStart + bestLength).joinToString(":") { it.toString(16) }
    return "$before::$after"
}

private fun normalizeDnsName(value: String): String? {
    val ascii = runCatching {
        java.net.IDN.toASCII(value, java.net.IDN.ALLOW_UNASSIGNED)
    }.getOrNull()?.lowercase() ?: return null
    if (ascii.isEmpty() || ascii.length > 253) return null
    val labels = ascii.split('.')
    if (labels.any { it.isEmpty() || it.length > 63 }) return null
    if (labels.any { it.startsWith('-') || it.endsWith('-') }) return null
    if (labels.any { label -> label.any { !it.isLetterOrDigit() && it != '-' } }) return null
    return ascii
}

data class ProbeEndpointIdentity(
    val endpointKey: String,
    val infrastructureKey: String,
    val admissionGroup: String,
    val approval: ProbeEndpointApproval,
    val allowedProtocols: Set<ProbeProtocol>,
    val allowedTargets: Set<String>,
    val limits: ProbeEndpointLimits = ProbeEndpointLimits(),
) {
    init {
        require(normalizeHost(endpointKey) == endpointKey)
        require(infrastructureKey == "system-dns" || normalizeHost(infrastructureKey) == infrastructureKey)
        require(admissionGroup.isNotBlank())
        require(allowedProtocols.isNotEmpty())
        require(allowedTargets.isNotEmpty())
    }
}

data class ProbeEndpoint(
    val targetKey: String,
    val identity: ProbeEndpointIdentity,
) {
    init { require(targetKey.isNotBlank()) }
}

fun interface ProbeEndpointResolver {
    fun resolve(config: ProbeConfig): ProbeEndpoint
}

/** Typed host/IP policy map used for the initial endpoint and every redirect/bootstrap/address hop. */
fun interface ProbeEndpointPolicyIndex {
    fun resolve(attempt: ProbeAttempt): ProbeEndpointIdentity?
}

data class ProbeExecutionTarget(
    val identity: ProbeEndpointIdentity,
    val protocol: ProbeProtocol,
    val targetKey: String,
) {
    init {
        require(targetKey.isNotBlank())
        require(protocol in identity.allowedProtocols)
        require(targetKey in identity.allowedTargets)
    }
}

interface ProbeAdmissionGate {
    /** Non-mutating eligibility check; never opens a socket. */
    suspend fun authorizeExecution(
        target: ProbeExecutionTarget,
        mode: ProbeMode,
    ): AdmissionDecision

    /** Scoped to the initial target and the mode; re-checks every hop. */
    fun scoped(target: ProbeExecutionTarget, mode: ProbeMode): ProbeAdmission
}

data class ProbeHistoryState(
    val current: ProbeState,
    val networklessSkipped: ProbeResult.Skipped?,
) {
    init {
        require(networklessSkipped == null || networklessSkipped.context.networkId == null)
        require(networklessSkipped == null || networklessSkipped.context.probe == current.context.probe)
        require(
            networklessSkipped == null ||
                networklessSkipped.reason == SkipReason.UNSUPPORTED ||
                networklessSkipped.reason == SkipReason.NO_NETWORK,
        )
    }
}

interface ProbeHistoryRepository {
    /**
     * Current-network state plus the separate networkless skip, if any.
     * When networkId is null, networklessSkipped is null so the skip is not duplicated in current.
     * includeNetworkless = false forces networklessSkipped = null.
     */
    fun observeState(
        keys: Set<ProbeKey>,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
    ): Flow<Map<ProbeKey, ProbeHistoryState>>

    fun observeRecent(
        key: ProbeKey,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
        limit: Int,
    ): Flow<List<ProbeResult>>
}
