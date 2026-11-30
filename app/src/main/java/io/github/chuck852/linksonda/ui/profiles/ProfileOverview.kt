package io.github.chuck852.linksonda.ui.profiles

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
import io.github.chuck852.linksonda.ui.checks.currentResultStatus
import io.github.chuck852.linksonda.ui.overview.GroupUiSummary
import io.github.chuck852.linksonda.ui.overview.ManualCheckState
import io.github.chuck852.linksonda.ui.overview.NetworkUiSummary
import io.github.chuck852.linksonda.ui.overview.OverviewFreshness
import io.github.chuck852.linksonda.ui.overview.OverviewMonitoring
import io.github.chuck852.linksonda.ui.overview.OverviewUiState
import io.github.chuck852.linksonda.ui.overview.ProfileUiSummary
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
): OverviewUiState {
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
            ProbeListItem(
                config = config,
                state = config.historyState(
                    history[config.key], activeRunning, schedule.interval, now, network?.id,
                ),
                groupId = id,
                groupName = name,
                isEnabled = config.id !in disabledProbeIds,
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

    val probeStates = probes.filter { it.isEnabled }.map { it.state }
    val latestCompleted = probeStates.mapNotNull { it.lastCompleted }.maxByOrNull { it.recordedAt }
    val lastUpdatedSecondsAgo = latestCompleted?.let {
        java.time.Duration.between(it.recordedAt, now).seconds.coerceAtLeast(0)
    }
    val profileStatus = aggregateStatus(probeStates)
    val freshness = when {
        probeStates.isEmpty() || probeStates.none { it.lastCompleted != null } ->
            OverviewFreshness.MISSING
        probeStates.all { it.freshness == ProbeFreshness.FRESH } -> OverviewFreshness.FRESH
        else -> OverviewFreshness.STALE
    }
    return OverviewUiState(
        aggregateStatus = profileStatus,
        freshness = freshness,
        lastUpdatedSecondsAgo = lastUpdatedSecondsAgo,
        monitoring = OverviewMonitoring.NOT_CONFIGURED,
        network = NetworkUiSummary(
            contextKnown = network != null,
            transports = network?.transports ?: emptySet(),
            validation = network?.validation ?: NetworkValidation.UNKNOWN,
        ),
        activeProfile = ProfileUiSummary(
            id = id.value,
            name = name,
            intervalSeconds = schedule.interval.inWholeSeconds.coerceAtLeast(1),
        ),
        groups = groups,
        probes = probes,
        manualCheck = when {
            activeRunning.isNotEmpty() -> ManualCheckState.RUNNING
            probeStates.isEmpty() -> ManualCheckState.NO_ENABLED_CHECKS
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
    val states = items.filter { it.isEnabled }.map { it.state }
    return GroupUiSummary(
        id = id,
        name = name,
        status = aggregateStatus(states),
        availableProbes = states.count { it.currentResultStatus() == ProbeStatus.UP },
        totalProbes = items.size,
        enabledProbes = states.size,
    )
}

/** Summarizes current observations for this profile or group. */
private fun aggregateStatus(states: List<ProbeState>): AggregateStatus {
    val statuses = states.map { it.currentResultStatus() }
    return when {
        statuses.none { it == ProbeStatus.UP || it == ProbeStatus.DOWN } -> AggregateStatus.UNKNOWN
        statuses.all { it == ProbeStatus.UP } -> AggregateStatus.AVAILABLE
        statuses.all { it == ProbeStatus.DOWN } -> AggregateStatus.UNAVAILABLE
        else -> AggregateStatus.PARTIAL
    }
}

private fun ProbeConfig.historyState(
    history: ProbeHistoryState?,
    running: Set<ProbeKey>,
    interval: Duration,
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
    val status = when (val outcome = completed?.outcome) {
        null -> ProbeStatus.UNKNOWN
        ProbeOutcome.Matched -> ProbeStatus.UP
        is ProbeOutcome.Failed -> ProbeStatus.DOWN
        is ProbeOutcome.Inconclusive, is ProbeOutcome.Restricted -> ProbeStatus.PENDING
    }
    val freshness = when {
        completed == null -> ProbeFreshness.MISSING
        java.time.Duration.between(completed.recordedAt, now) <=
            java.time.Duration.ofMillis(interval.inWholeMilliseconds * 2) ->
            ProbeFreshness.FRESH
        else -> ProbeFreshness.STALE
    }
    return ProbeState(
        context = context,
        status = status,
        lifecycle = if (key in running) ProbeLifecycle.RUNNING else ProbeLifecycle.IDLE,
        freshness = freshness,
        lastCompleted = completed,
        lastSkipped = skipped,
    )
}
