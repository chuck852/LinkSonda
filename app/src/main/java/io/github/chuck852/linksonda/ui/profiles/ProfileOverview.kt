package io.github.chuck852.linksonda.ui.profiles

import io.github.chuck852.linksonda.domain.ProbeAvailability
import io.github.chuck852.linksonda.domain.aggregateProbeAvailability
import io.github.chuck852.linksonda.domain.reduceProbeStatus
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
import io.github.chuck852.linksonda.storage.ProfileStatusHistory
import io.github.chuck852.linksonda.ui.overview.GroupUiSummary
import io.github.chuck852.linksonda.ui.overview.ManualCheckState
import io.github.chuck852.linksonda.ui.overview.OverviewFreshness
import io.github.chuck852.linksonda.ui.overview.OverviewMonitoring
import io.github.chuck852.linksonda.ui.overview.OverviewUiState
import io.github.chuck852.linksonda.ui.overview.ProfileUiSummary
import io.github.chuck852.linksonda.ui.overview.ProtocolUiSummary
import io.github.chuck852.linksonda.ui.overview.networkUiSummary
import java.time.Instant
import kotlin.time.Duration

const val UNGROUPED_GROUP_ID = "__ungrouped"

/**
 * Read-only projection of a stored profile. Every probe starts as UNKNOWN/MISSING; a result is
 * shown only when the history repository has one for the exact probe revision and network.
 */
fun MonitoringProfile.toOverviewUiState(
    ungroupedGroupName: String,
    history: Map<ProbeKey, ProbeHistoryState> = emptyMap(),
    running: Set<ProbeKey> = emptySet(),
    now: Instant = Instant.now(),
    network: NetworkSnapshot? = null,
    statusHistory: ProfileStatusHistory? = null,
    networkKnownOffline: Boolean = false,
    manualRunning: Set<ProbeKey> = emptySet(),
    approvedHttpsProbeIds: Set<ProbeId> = emptySet(),
): OverviewUiState {
    val reductions = statusHistory?.takeIf { it.profileId == id && it.networkId == network?.id }
        ?.reductions.orEmpty()
    val freshFor = schedule.interval * 2
    val configs = preset.probes.associateBy { it.id }
    val profileKeys = preset.probes.map { it.key }.toSet()
    val activeRunning = running.intersect(profileKeys)
    val assigned = mutableSetOf<ProbeId>()
    val groups = mutableListOf<GroupUiSummary>()
    val probes = mutableListOf<ProbeListItem>()

    fun addGroup(id: String, name: String, members: List<ProbeConfig>) {
        if (members.isEmpty()) return
        val items = members.map { config ->
            assigned += config.id
            val enabled = config.id !in disabledProbeIds
            val lifecycle = if (config.key in activeRunning) ProbeLifecycle.RUNNING else ProbeLifecycle.IDLE
            val reduction = reductions[config.key]?.takeIf { enabled }?.let {
                reduceProbeStatus(it, it.state.context, thresholds, now, freshFor, lifecycle = lifecycle)
            }
            val raw = config.historyState(history[config.key], lifecycle, freshFor, now, network?.id)
            ProbeListItem(
                config = config,
                state = reduction?.state?.let { measured ->
                    if (measured.lastCompleted != null || raw.lastCompleted == null && raw.lastSkipped == null) {
                        measured
                    } else {
                        raw
                    }
                } ?: raw,
                confirmedStatus = reduction?.confirmedStatus ?: ProbeStatus.UNKNOWN,
                evidenceFreshness = reduction?.evidenceFreshness ?: ProbeFreshness.MISSING,
                groupId = id,
                groupName = name,
                isEnabled = enabled,
                measurement = if (raw.lastCompleted != null || raw.lastSkipped != null) raw else reduction?.state ?: raw,
                isNetworkControl = config.id in networkControlProbeIds,
                isBackgroundHttpsApproved = config.id in approvedHttpsProbeIds,
            )
        }
        groups += groupSummary(id, name, items)
        probes += items
    }
    for (group in this.groups) {
        val members = group.probeIds.mapNotNull(configs::get).filterNot { it.id in assigned }
        addGroup(group.name, group.name, members)
    }
    addGroup(UNGROUPED_GROUP_ID, ungroupedGroupName, preset.probes.filterNot { it.id in assigned })

    val networkProbes = probes.filter { it.isNetworkControl }
    val profileSummary = aggregateProbeAvailability(networkProbes.map { it.availability() })
    val lastUpdatedSecondsAgo = networkProbes.asSequence().filter { it.isEnabled }
        .mapNotNull { reductions[it.key]?.lastEvidenceAt }.maxOrNull()?.let {
            java.time.Duration.between(it, now).seconds.coerceAtLeast(0)
        }
    val protocols = probes.groupBy { it.protocol }.map { (protocol, items) ->
        val summary = aggregateProbeAvailability(items.map { it.availability() })
        ProtocolUiSummary(protocol, summary.status, summary.enabledCount)
    }.filter { it.enabledProbes > 0 }
    val visibleNetworkProbes = networkProbes.filter { it.isEnabled }
    val lastObservedAt = visibleNetworkProbes.ifEmpty { probes.filter { it.isEnabled } }.asSequence()
        .mapNotNull { it.lastCompleted?.recordedAt }
        .maxOrNull()
    val lastObservationAge = lastObservedAt?.let {
        java.time.Duration.between(it, now).seconds.coerceAtLeast(0)
    }
    return OverviewUiState(
        aggregateStatus = profileSummary.status,
        freshness = when (profileSummary.evidenceFreshness) {
            ProbeFreshness.MISSING -> OverviewFreshness.MISSING
            ProbeFreshness.FRESH -> OverviewFreshness.FRESH
            ProbeFreshness.STALE -> OverviewFreshness.STALE
        },
        lastUpdatedSecondsAgo = lastUpdatedSecondsAgo,
        lastObservationAge = lastObservationAge,
        monitoring = OverviewMonitoring.NOT_CONFIGURED,
        network = networkUiSummary(network, networkKnownOffline),
        activeProfile = ProfileUiSummary(
            id = id.value,
            name = name,
            intervalSeconds = schedule.interval.inWholeSeconds.coerceAtLeast(1),
        ),
        groups = groups,
        protocols = protocols,
        probes = probes,
        manualCheck = when {
            manualRunning.any(activeRunning::contains) -> ManualCheckState.RUNNING
            probes.none { it.isEnabled } -> ManualCheckState.NO_ENABLED_CHECKS
            else -> ManualCheckState.IDLE
        },
        isDemo = false,
    )
}

private fun groupSummary(
    id: String,
    name: String,
    items: List<ProbeListItem>,
): GroupUiSummary {
    val summary = aggregateProbeAvailability(items.map { it.availability() })
    return GroupUiSummary(
        id = id,
        name = name,
        status = summary.status,
        availableProbes = summary.upCount,
        totalProbes = items.size,
        enabledProbes = summary.enabledCount,
    )
}

private fun ProbeListItem.availability() = ProbeAvailability(confirmedStatus, evidenceFreshness, isEnabled)

private fun ProbeConfig.historyState(
    history: ProbeHistoryState?,
    lifecycle: ProbeLifecycle,
    freshFor: Duration,
    now: Instant,
    networkId: NetworkId?,
): ProbeState {
    // The history flow and the current network can update on different frames. Never attach a row
    // captured on another network to the current network's state. A null current network only
    // matches genuinely networkless rows; it is not a wildcard.
    val current = history?.current?.takeIf { it.context.networkId == networkId }
    val completed = current?.lastCompleted
    val skipped = current?.lastSkipped ?: history?.networklessSkipped?.takeIf { completed == null }
    val context = completed?.context ?: skipped?.context ?: ProbeContext(key, null)
    return ProbeState(
        context = context,
        status = ProbeStatus.UNKNOWN,
        lifecycle = lifecycle,
        freshness = ageOf(completed?.recordedAt, now, freshFor),
        lastCompleted = completed,
        lastSkipped = skipped,
    )
}

private fun ageOf(recordedAt: Instant?, now: Instant, freshFor: Duration): ProbeFreshness {
    if (recordedAt == null) return ProbeFreshness.MISSING
    val age = java.time.Duration.between(recordedAt, now)
    return if (!age.isNegative && age <= java.time.Duration.ofMillis(freshFor.inWholeMilliseconds)) {
        ProbeFreshness.FRESH
    } else {
        ProbeFreshness.STALE
    }
}
