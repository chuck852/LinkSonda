package io.github.chuck852.linksonda.ui.profiles

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeGroup
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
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
    val assigned = mutableSetOf<io.github.chuck852.linksonda.domain.ProbeId>()
    val groups = mutableListOf<GroupUiSummary>()
    val probes = mutableListOf<ProbeListItem>()

    for (group in this.groups) {
        addGroup(
            group,
            configs,
            assigned,
            groups,
            probes,
            history,
            activeRunning,
            schedule.interval,
            now,
            network?.id,
        )
    }
    val ungrouped = preset.probes.filterNot { it.id in assigned }
    if (ungrouped.isNotEmpty()) {
        val group = groupSummary(
            id = UNGROUPED_GROUP_ID,
            name = ungroupedGroupName,
            states = ungrouped.map {
                it.historyState(history[it.key], activeRunning, schedule.interval, now, network?.id)
            },
        )
        groups += group
        probes += ungrouped.map { config ->
            ProbeListItem(
                config,
                config.historyState(history[config.key], activeRunning, schedule.interval, now, network?.id),
                group.id,
                group.name,
            )
        }
    }
    val probeStates = probes.map { it.state }
    val latestCompleted = probes.mapNotNull { it.lastCompleted }.maxByOrNull { it.recordedAt }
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
        manualCheck = if (activeRunning.isEmpty()) ManualCheckState.IDLE else ManualCheckState.RUNNING,
        isDemo = false,
    )
}

private fun addGroup(
    group: ProbeGroup,
    configs: Map<io.github.chuck852.linksonda.domain.ProbeId, ProbeConfig>,
    assigned: MutableSet<io.github.chuck852.linksonda.domain.ProbeId>,
    groups: MutableList<GroupUiSummary>,
    probes: MutableList<ProbeListItem>,
    history: Map<ProbeKey, ProbeHistoryState>,
    running: Set<ProbeKey>,
    interval: Duration,
    now: Instant,
    networkId: NetworkId?,
) {
    val members = group.probeIds.mapNotNull(configs::get).filter { it.id !in assigned }
    if (members.isEmpty()) return
    val states = members.map {
        it.historyState(history[it.key], running, interval, now, networkId)
    }
    val summary = groupSummary(group.name, group.name, states)
    groups += summary
    probes += members.mapIndexed { index, config ->
        assigned += config.id
        ProbeListItem(config, states[index], summary.id, summary.name)
    }
}

private fun groupSummary(
    id: String,
    name: String,
    states: List<ProbeState>,
): GroupUiSummary {
    val available = states.count { it.status == ProbeStatus.UP }
    return GroupUiSummary(
        id = id,
        name = name,
        status = aggregateStatus(states),
        availableProbes = available,
        totalProbes = states.size,
    )
}

/**
 * A single failure is partial, not a global outage. Only a fully observed, fresh set of DOWN
 * results is UNAVAILABLE; stale, missing, pending or mixed results are PARTIAL.
 */
private fun aggregateStatus(states: List<ProbeState>): AggregateStatus {
    if (states.isEmpty() || states.all { it.status == ProbeStatus.UNKNOWN }) {
        return AggregateStatus.UNKNOWN
    }
    val allDownFresh = states.all { it.status == ProbeStatus.DOWN && it.freshness == ProbeFreshness.FRESH }
    val allUpFresh = states.all { it.status == ProbeStatus.UP && it.freshness == ProbeFreshness.FRESH }
    return when {
        allUpFresh -> AggregateStatus.AVAILABLE
        allDownFresh -> AggregateStatus.UNAVAILABLE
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
        java.time.Duration.between(completed.recordedAt, now).seconds <= interval.inWholeSeconds * 2 ->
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
