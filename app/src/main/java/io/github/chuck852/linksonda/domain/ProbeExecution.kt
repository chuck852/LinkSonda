package io.github.chuck852.linksonda.domain

import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class ProbeExecutionOutcome(
    val result: ProbeResult,
    val network: NetworkSnapshot?,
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
        if (result is ProbeResult.Skipped && network == null) {
            require(result.reason == SkipReason.UNSUPPORTED || result.reason == SkipReason.NO_NETWORK) {
                "Only pre-network skips may omit the snapshot"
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

private fun String.isNormalizedHostKey(): Boolean {
    if (isBlank() || this != lowercase() || endsWith(".")) return false
    if (any { it.code > 127 }) return false
    if (contains("://") || contains('/') || contains('@') || any(Char::isWhitespace)) return false
    if (contains(':')) {
        if (!contains("::") && split(':').any { it == "0" || it.startsWith('0') }) return false
        return isCanonicalIpv6Literal()
    }
    return split('.').all { label ->
        label.isNotEmpty() && label.length <= 63 &&
            !label.startsWith('-') && !label.endsWith('-')
    }
}

private fun String.isCanonicalIpv6Literal(): Boolean {
    if (isEmpty()) return false
    val first = indexOf("::")
    if (first >= 0 && first != lastIndexOf("::")) return false
    val head = if (first >= 0) substring(0, first) else this
    val tail = if (first >= 0) substring(first + 2) else ""
    fun parts(value: String): List<String> =
        if (value.isEmpty()) emptyList() else value.split(':')
    fun isGroup(value: String): Boolean =
        value.matches(Regex("[0-9a-f]{1,4}")) &&
            (value == "0" || !value.startsWith('0'))
    val headParts = parts(head)
    val tailParts = parts(tail)
    if (!headParts.all(::isGroup) || !tailParts.all(::isGroup)) return false
    val count = headParts.size + tailParts.size
    return if (first >= 0) count < 8 else count == 8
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
        require(endpointKey.isNormalizedHostKey())
        require(infrastructureKey == "system-dns" || infrastructureKey.isNormalizedHostKey())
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

interface ProbeAdmissionGate {
    /** Non-mutating eligibility check; never opens a socket. */
    suspend fun authorizeExecution(
        identity: ProbeEndpointIdentity,
        mode: ProbeMode,
    ): AdmissionDecision

    /** Scoped to the initial identity and the mode; re-checks every hop. */
    fun scoped(identity: ProbeEndpointIdentity, mode: ProbeMode): ProbeAdmission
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
