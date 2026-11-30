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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.CellularTechnology
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.ui.components.DemoBanner
import io.github.chuck852.linksonda.ui.components.EmptyState
import io.github.chuck852.linksonda.ui.components.LabeledValue
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.checks.ProbeListItem
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.theme.AggregateStatusBadge
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import io.github.chuck852.linksonda.ui.theme.LinkSondaTheme
import io.github.chuck852.linksonda.ui.theme.ProbeLifecycleBadge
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
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(LinkSondaSpacing.screen),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.screen),
    ) {
        if (state.isDemo) {
            item { DemoBanner() }
        }

        item { ProfileResultsCard(state) }
        if (!state.isDemo) {
            item { CurrentNetworkCard(state.network) }
        }
        item { ProfileCard(state.activeProfile, onOpenProfiles) }
        if (!state.isDemo && monitoringContent != null) {
            item { monitoringContent() }
        }

        item { SectionHeader(stringResource(R.string.overview_groups_title)) }
        if (state.groups.isEmpty()) {
            item {
                EmptyState(
                    title = R.string.overview_groups_empty_title,
                    body = if (state.activeProfile == null) {
                        R.string.overview_groups_no_profile_body
                    } else {
                        R.string.overview_groups_empty_body
                    },
                )
            }
        } else {
            items(state.groups, key = { it.id }) { group ->
                GroupCard(
                    group = group,
                    probes = state.probesFor(group.id),
                    isDemo = state.isDemo,
                    onClick = { onGroupClick(group) },
                )
            }
        }

        item {
            ManualCheckCard(
                state = state.manualCheck,
                isDemo = state.isDemo,
                onRun = onRunManualCheck,
                onCancel = onCancelManualCheck,
            )
        }
        if (state.protocols.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.overview_protocol_results)) }
            items(state.protocols, key = { it.protocol }) { protocol ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(protocol.protocol.label()))
                    AggregateStatusBadge(protocol.status, label = protocol.status.profileResultsLabel(false))
                }
            }
        }
        if (state.diagnostics.isNotEmpty()) {
            item { DiagnosticExplanations(state.diagnostics) }
        }
    }
}

@Composable
private fun ProfileResultsCard(state: OverviewUiState) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
        ) {
            Text(
                text = stringResource(
                    if (state.isDemo) R.string.overview_availability_title else R.string.overview_profile_results,
                ),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AggregateStatusBadge(
                status = state.aggregateStatus,
                label = state.aggregateStatus.profileResultsLabel(state.isDemo),
            )
            Text(
                text = freshnessText(state),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LabeledValue(
                label = stringResource(R.string.overview_monitoring_label),
                value = stringResource(state.monitoring.label()),
            )
            if (state.isDemo) {
                LabeledValue(
                    label = stringResource(R.string.overview_network_label),
                    value = networkText(state.network),
                )
            }
        }
    }
}

@Composable
private fun CurrentNetworkCard(network: NetworkUiSummary) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            SectionHeader(stringResource(R.string.network_context_current))
            NetworkContextValues(network)
        }
    }
}

@Composable
private fun ProfileCard(profile: ProfileUiSummary?, onOpenProfiles: (() -> Unit)?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
        ) {
            Text(
                text = stringResource(R.string.overview_profile_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = profile?.name ?: stringResource(R.string.overview_profile_none),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (profile != null) {
                Text(
                    text = stringResource(R.string.overview_profile_schedule, profile.intervalSeconds),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (onOpenProfiles != null) {
                Text(
                    text = stringResource(R.string.overview_profile_none_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onOpenProfiles) {
                    Text(stringResource(R.string.overview_profile_manage))
                }
            }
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
private fun ManualCheckCard(
    state: ManualCheckState,
    isDemo: Boolean,
    onRun: (() -> Unit)?,
    onCancel: (() -> Unit)?,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            Text(
                text = stringResource(R.string.overview_manual_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    when (state) {
                        ManualCheckState.UNAVAILABLE -> R.string.overview_manual_unavailable
                        ManualCheckState.NO_ENABLED_CHECKS -> R.string.overview_manual_no_enabled_checks
                        ManualCheckState.IDLE, ManualCheckState.RUNNING -> R.string.overview_manual_body
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state == ManualCheckState.RUNNING) {
                ProbeLifecycleBadge(lifecycle = ProbeLifecycle.RUNNING)
                Text(
                    text = stringResource(R.string.overview_manual_running),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isDemo && state == ManualCheckState.IDLE) {
                Text(
                    text = stringResource(R.string.overview_manual_demo),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val isRunning = state == ManualCheckState.RUNNING
            val onClick = if (isRunning) onCancel else onRun
            Button(
                onClick = { onClick?.invoke() },
                enabled = onClick != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (!isRunning) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.size(LinkSondaSpacing.small))
                }
                Text(
                    stringResource(
                        if (isRunning) R.string.action_cancel else R.string.action_run_check,
                    ),
                )
            }
        }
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
