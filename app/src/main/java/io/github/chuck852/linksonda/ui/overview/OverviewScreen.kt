package io.github.chuck852.linksonda.ui.overview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.CellularTechnology
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.ui.components.DemoBanner
import io.github.chuck852.linksonda.ui.components.Disclosure
import io.github.chuck852.linksonda.ui.components.LabeledValue
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.checks.ObservedResult
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
import io.github.chuck852.linksonda.ui.checks.observedResult
import io.github.chuck852.linksonda.ui.checks.observedResultText
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.theme.AggregateStatusBadge
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import io.github.chuck852.linksonda.ui.theme.LinkSondaTheme
import io.github.chuck852.linksonda.ui.theme.semanticTone

@Composable
fun OverviewScreen(
    state: OverviewUiState,
    onGroupClick: (GroupUiSummary) -> Unit,
    onRunManualCheck: (() -> Unit)?,
    onCancelManualCheck: (() -> Unit)? = null,
    onOpenProfiles: (() -> Unit)? = null,
    monitoringContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    onProbeClick: ((ProbeListItem) -> Unit)? = null,
    reportContent: (@Composable () -> Unit)? = null,
) {
    val visible = state.probes.filter { it.isEnabled }.sortedBy { it.observedResult.ordinal }
    val (network, resources) = visible.partition { it.isNetworkControl }
    Column(modifier = modifier.fillMaxSize()) {
        if (state.activeProfile != null) {
            ManualCheckAction(
                state = state.manualCheck,
                resourcesOnly = resources.isNotEmpty() && network.isEmpty(),
                onRun = onRunManualCheck,
                onCancel = onCancelManualCheck,
            )
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            if (state.isDemo) item("demo") { DemoBanner() }
            if (reportContent != null) item("report-actions") { reportContent() }
            item("summary") { CurrentReading(state, network.ifEmpty { resources }, onOpenProfiles) }

            if (monitoringContent != null && !state.isDemo && state.activeProfile != null) {
                item("monitoring") {
                    Disclosure(
                        title = stringResource(R.string.monitoring_card_title),
                        summary = stringResource(state.monitoring.label()),
                    ) {
                        if (network.isNotEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.overview_monitoring_confirmed,
                                    stringResource(requireNotNull(state.aggregateStatus.profileResultsLabel(false))),
                                ),
                                modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        monitoringContent()
                    }
                }
            }

            if (state.isDemo) {
                items(state.groups, key = { "demo-group:${it.id}" }) { group ->
                    GroupCard(
                        group = group,
                        probes = state.probesFor(group.id),
                        isDemo = true,
                        onClick = { onGroupClick(group) },
                    )
                }
            } else {
                if (network.isNotEmpty()) {
                    item("network-title") { SectionHeader(stringResource(R.string.overview_network_resources)) }
                    items(network, key = { "resource:${it.id.value}" }) { probe ->
                        ObservedResourceCard(probe, onProbeClick)
                    }
                }
                if (resources.isNotEmpty()) {
                    item("resources-title") { SectionHeader(stringResource(R.string.overview_other_resources)) }
                    items(resources, key = { "resource:${it.id.value}" }) { probe ->
                        ObservedResourceCard(probe, onProbeClick)
                    }
                }
                if (state.network.contextKnown && !state.network.knownOffline) {
                    item("network-context") {
                        Disclosure(title = stringResource(R.string.network_context_current)) {
                            Column(
                                modifier = Modifier.padding(LinkSondaSpacing.screen),
                                verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
                            ) {
                                NetworkContextValues(state.network)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CurrentReading(
    state: OverviewUiState,
    results: List<ProbeListItem>,
    onOpenProfiles: (() -> Unit)?,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
        ) {
            SectionHeader(state.activeProfile?.name ?: stringResource(R.string.overview_profile_none))
            Text(
                stringResource(R.string.overview_measurement_point_android, networkText(state.network)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.isDemo) {
                AggregateStatusBadge(state.aggregateStatus)
                Text(freshnessText(state), style = MaterialTheme.typography.bodyMedium)
            } else if (state.activeProfile != null) {
                val age = state.lastObservationAge
                Text(
                    text = when {
                        age == null -> stringResource(R.string.overview_freshness_missing)
                        results.none { it.freshness == ProbeFreshness.FRESH } ->
                            stringResource(R.string.overview_freshness_stale_updated, age)
                        else -> stringResource(R.string.overview_freshness_updated, age)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (results.isNotEmpty()) {
                    val counts = results.groupingBy { it.observedResult }.eachCount()
                    val summary = ObservedResult.entries.mapNotNull { result ->
                        counts[result]?.let {
                            stringResource(R.string.overview_result_count, it, stringResource(result.label))
                        }
                    }
                    Text(summary.joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                }
                if (state.manualCheck == ManualCheckState.NO_ENABLED_CHECKS) {
                    Text(stringResource(R.string.overview_manual_no_enabled_checks))
                }
            } else if (onOpenProfiles != null) {
                Button(
                    onClick = onOpenProfiles,
                    modifier = Modifier.heightIn(min = LinkSondaSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.overview_profile_manage))
                }
            }
        }
    }
}

@Composable
private fun ObservedResourceCard(probe: ProbeListItem, onProbeClick: ((ProbeListItem) -> Unit)?) {
    Card(
        onClick = { onProbeClick?.invoke(probe) },
        enabled = onProbeClick != null,
        modifier = Modifier.fillMaxWidth().heightIn(min = LinkSondaSpacing.minTouchTarget),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen, vertical = LinkSondaSpacing.small),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
        ) {
            Text(probe.config.name, style = MaterialTheme.typography.titleMedium)
            Text(
                text = probe.observedResultText(),
                style = MaterialTheme.typography.bodyMedium,
                color = when (probe.observedResult) {
                    ObservedResult.NO_RESPONSE -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                text = stringResource(
                    R.string.profile_check_detail, stringResource(probe.protocol.label()), probe.groupName,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupCard(
    group: GroupUiSummary,
    probes: List<ProbeListItem>,
    isDemo: Boolean,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleMedium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
                verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
            ) {
                AggregateStatusBadge(status = group.status, label = group.status.profileResultsLabel(isDemo))
                Text(
                    text = when {
                        !isDemo && group.enabledProbes == 0 ->
                            stringResource(R.string.overview_group_no_enabled_checks)
                        group.status == AggregateStatus.UNKNOWN ->
                            pluralStringResource(
                                if (group.enabledProbes == group.totalProbes) {
                                    R.plurals.overview_group_configured_probes
                                } else {
                                    R.plurals.overview_group_enabled_probes
                                },
                                group.enabledProbes,
                                group.enabledProbes,
                            )
                        else -> pluralStringResource(
                            if (isDemo) R.plurals.overview_group_probes else R.plurals.overview_group_matched,
                            group.enabledProbes,
                            group.availableProbes,
                            group.enabledProbes,
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isDemo || group.enabledProbes > 0) {
                AvailabilityBar(
                    statuses = probes.filter { it.isEnabled }.map {
                        if (isDemo) it.status else it.confirmedStatus
                    },
                    totalProbes = group.enabledProbes,
                )
            }
        }
    }
}

private fun AggregateStatus.profileResultsLabel(isDemo: Boolean): Int? {
    if (isDemo) return null
    return when (this) {
        AggregateStatus.AVAILABLE -> R.string.overview_results_matched
        AggregateStatus.UNAVAILABLE -> R.string.overview_results_failed
        AggregateStatus.PARTIAL -> R.string.overview_results_mixed_or_incomplete
        AggregateStatus.UNKNOWN -> R.string.overview_results_no_conclusive
    }
}

@Composable
private fun AvailabilityBar(statuses: List<ProbeStatus>, totalProbes: Int) {
    val segments = when {
        statuses.isNotEmpty() -> statuses
        totalProbes > 0 -> List(totalProbes) { ProbeStatus.UNKNOWN }
        else -> listOf(ProbeStatus.UNKNOWN)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(percent = 50))
            .clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (status in segments) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(LinkSondaTheme.semanticColors.forTone(status.semanticTone()).accent),
            )
        }
    }
}

@Composable
private fun ManualCheckAction(
    state: ManualCheckState,
    resourcesOnly: Boolean,
    onRun: (() -> Unit)?,
    onCancel: (() -> Unit)?,
) {
    val isRunning = state == ManualCheckState.RUNNING
    val onClick = if (isRunning) onCancel else onRun
    val label = when {
        isRunning -> R.string.overview_cancel_check
        resourcesOnly -> R.string.overview_run_resources
        else -> R.string.overview_check_network
    }
    Button(
        onClick = { onClick?.invoke() },
        enabled = onClick != null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = LinkSondaSpacing.screen)
            .heightIn(min = LinkSondaSpacing.minTouchTarget)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (!isRunning) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(LinkSondaSpacing.small))
        }
        Text(stringResource(label))
    }
}

@Composable
private fun freshnessText(state: OverviewUiState): String {
    val seconds = state.lastUpdatedSecondsAgo
    return when {
        state.freshness == OverviewFreshness.MISSING && seconds != null ->
            stringResource(R.string.overview_evidence_incomplete, seconds)
        state.freshness == OverviewFreshness.MISSING -> stringResource(
            if (state.isDemo) R.string.overview_freshness_missing else R.string.overview_evidence_missing,
        )
        seconds == null && state.freshness == OverviewFreshness.FRESH ->
            stringResource(R.string.overview_freshness_fresh)

        seconds == null -> stringResource(R.string.overview_freshness_stale)
        state.freshness == OverviewFreshness.FRESH ->
            stringResource(R.string.overview_freshness_updated, seconds)

        else -> stringResource(
            if (state.isDemo) R.string.overview_freshness_stale_updated else R.string.overview_freshness_incomplete,
            seconds,
        )
    }
}

@Composable
internal fun networkText(network: NetworkUiSummary): String {
    if (network.knownOffline) return stringResource(R.string.overview_network_none)
    if (!network.contextKnown) return stringResource(R.string.overview_network_unknown)
    val parts = mutableListOf<String>()
    for (transport in network.transports.sortedBy { it.ordinal }) {
        parts += stringResource(transport.label())
    }
    if (parts.isEmpty()) parts += stringResource(R.string.network_context_transport_unknown)
    parts += stringResource(network.validation.label())
    return parts.joinToString(" · ")
}

@Composable
internal fun NetworkContextValues(network: NetworkUiSummary) {
    Text(networkText(network), style = MaterialTheme.typography.bodyMedium)
    if (!network.contextKnown || network.knownOffline) return

    val unknown = stringResource(R.string.network_context_unknown)
    val families = mutableListOf<String>()
    for (family in network.ipFamilies.sortedBy { it.ordinal }) {
        families += stringResource(family.label())
    }
    LabeledValue(
        label = stringResource(R.string.network_context_ip_families),
        value = families.joinToString(" · ").ifEmpty { unknown },
    )
    LabeledValue(
        label = stringResource(R.string.network_context_vpn),
        value = when (network.vpn) {
            true -> stringResource(R.string.network_context_vpn_active)
            false -> stringResource(R.string.network_context_vpn_inactive)
            null -> unknown
        },
    )
    LabeledValue(
        label = stringResource(R.string.network_context_metering),
        value = when (network.metered) {
            true -> stringResource(R.string.network_context_metered)
            false -> stringResource(R.string.network_context_unmetered)
            null -> unknown
        },
    )
    if (NetworkTransport.CELLULAR in network.transports) {
        LabeledValue(
            label = stringResource(R.string.network_context_operator),
            value = network.cellular?.operator?.takeIf { it.isNotBlank() } ?: unknown,
        )
        LabeledValue(
            label = stringResource(R.string.network_context_technology),
            value = network.cellular?.technology?.let { stringResource(it.label()) } ?: unknown,
        )
    }
}

private fun OverviewMonitoring.label(): Int = when (this) {
    OverviewMonitoring.NOT_CONFIGURED -> R.string.overview_monitoring_not_configured
    OverviewMonitoring.RUNNING -> R.string.overview_monitoring_running
    OverviewMonitoring.PAUSED -> R.string.overview_monitoring_paused
    OverviewMonitoring.STOPPED -> R.string.monitoring_phase_idle
    OverviewMonitoring.STARTING -> R.string.monitoring_phase_starting
    OverviewMonitoring.STOPPING -> R.string.monitoring_phase_stopping
    OverviewMonitoring.INTERRUPTED -> R.string.monitoring_phase_interrupted
}

private fun NetworkTransport.label(): Int = when (this) {
    NetworkTransport.WIFI -> R.string.transport_wifi
    NetworkTransport.CELLULAR -> R.string.transport_cellular
    NetworkTransport.ETHERNET -> R.string.transport_ethernet
    NetworkTransport.VPN -> R.string.transport_vpn
    NetworkTransport.OTHER -> R.string.transport_other
}

private fun NetworkValidation.label(): Int = when (this) {
    NetworkValidation.VALIDATED -> R.string.network_validation_validated
    NetworkValidation.CAPTIVE_PORTAL -> R.string.network_validation_captive_portal
    NetworkValidation.UNVALIDATED -> R.string.network_validation_unvalidated
    NetworkValidation.UNKNOWN -> R.string.network_validation_unknown
}

private fun CellularTechnology.label(): Int = when (this) {
    CellularTechnology.GSM -> R.string.network_context_gsm
    CellularTechnology.GPRS -> R.string.network_context_gprs
    CellularTechnology.EDGE -> R.string.network_context_edge
    CellularTechnology.UMTS -> R.string.network_context_umts
    CellularTechnology.HSPA -> R.string.network_context_hspa
    CellularTechnology.CDMA -> R.string.network_context_cdma
    CellularTechnology.EVDO -> R.string.network_context_evdo
    CellularTechnology.LTE -> R.string.network_context_lte
    CellularTechnology.NR -> R.string.network_context_nr
    CellularTechnology.OTHER -> R.string.network_context_other_technology
}
