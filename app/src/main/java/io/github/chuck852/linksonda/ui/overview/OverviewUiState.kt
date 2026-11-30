package io.github.chuck852.linksonda.ui.overview

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.CellularNetworkDetails
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
import io.github.chuck852.linksonda.ui.checks.ProbeProtocol

enum class OverviewMonitoring { NOT_CONFIGURED, RUNNING, PAUSED, STOPPED, STARTING, STOPPING, INTERRUPTED }

enum class OverviewFreshness { MISSING, FRESH, STALE }

enum class ManualCheckState { UNAVAILABLE, NO_ENABLED_CHECKS, IDLE, RUNNING }

data class NetworkUiSummary(
    /** True after Android reports either a snapshot or the absence of a default network. */
    val contextKnown: Boolean = false,
    val transports: Set<NetworkTransport> = emptySet(),
    val validation: NetworkValidation = NetworkValidation.UNKNOWN,
    val knownOffline: Boolean = false,
    val ipFamilies: Set<IpFamily> = emptySet(),
    val metered: Boolean? = null,
    val cellular: CellularNetworkDetails? = null,
) {
    val vpn: Boolean?
        get() = if (contextKnown && !knownOffline && transports.isNotEmpty()) {
            NetworkTransport.VPN in transports
        } else {
            null
        }
}

internal fun networkUiSummary(network: NetworkSnapshot?, knownOffline: Boolean = false): NetworkUiSummary = NetworkUiSummary(
    contextKnown = network != null || knownOffline,
    transports = network?.transports.orEmpty(),
    validation = network?.validation ?: NetworkValidation.UNKNOWN,
    knownOffline = network == null && knownOffline,
    ipFamilies = network?.ipFamilies.orEmpty(),
    metered = network?.metered,
    cellular = network?.cellular,
)

data class ProfileUiSummary(
    val id: String,
    val name: String,
    val intervalSeconds: Long,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank())
        require(intervalSeconds > 0)
    }
}

data class GroupUiSummary(
    val id: String,
    val name: String,
    val status: AggregateStatus,
    val availableProbes: Int,
    val totalProbes: Int,
    val enabledProbes: Int = totalProbes,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank())
        require(totalProbes >= 0)
        require(enabledProbes in 0..totalProbes)
        require(availableProbes in 0..enabledProbes)
    }
}

data class ProtocolUiSummary(
    val protocol: ProbeProtocol,
    val status: AggregateStatus,
    val enabledProbes: Int,
)

/**
 * Presentation state for the overview and checks. Production starts from [Empty] until the
 * monitoring engine and local repositories provide confirmed results. Demo values exist only in the
 * debug source set.
 */
data class OverviewUiState(
    val aggregateStatus: AggregateStatus = AggregateStatus.UNKNOWN,
    val freshness: OverviewFreshness = OverviewFreshness.MISSING,
    val lastUpdatedSecondsAgo: Long? = null,
    val monitoring: OverviewMonitoring = OverviewMonitoring.NOT_CONFIGURED,
    val network: NetworkUiSummary = NetworkUiSummary(),
    val activeProfile: ProfileUiSummary? = null,
    val groups: List<GroupUiSummary> = emptyList(),
    val probes: List<ProbeListItem> = emptyList(),
    val manualCheck: ManualCheckState = ManualCheckState.UNAVAILABLE,
    val isDemo: Boolean = false,
    val protocols: List<ProtocolUiSummary> = emptyList(),
    val lastObservationAge: Long? = null,
) {
    init {
        require(lastUpdatedSecondsAgo == null || lastUpdatedSecondsAgo >= 0)
        require(lastObservationAge == null || lastObservationAge >= 0)
        require(groups.map { it.id }.distinct().size == groups.size)
        require(probes.map { it.id }.distinct().size == probes.size)
    }

    fun probesFor(groupId: String): List<ProbeListItem> =
        probes.filter { it.groupId == groupId }

    fun probe(id: ProbeId): ProbeListItem? = probes.firstOrNull { it.id == id }

    companion object {
        val Empty = OverviewUiState()
    }
}
