package io.github.chuck852.linksonda.ui.overview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.monitoring.MonitoringFailure
import io.github.chuck852.linksonda.monitoring.MonitoringPhase
import io.github.chuck852.linksonda.monitoring.MonitoringState
import io.github.chuck852.linksonda.ui.checks.display
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing

internal data class MonitoringActions(
    val start: (() -> Unit)?,
    val pause: () -> Unit,
    val resume: () -> Unit,
    val stop: () -> Unit,
)

@Composable
internal fun BackgroundMonitoringCard(
    state: MonitoringState,
    hasProfile: Boolean,
    eligible: Boolean,
    actions: MonitoringActions,
) {
    val phase = state.phase
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(LinkSondaSpacing.large),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            SectionHeader(stringResource(R.string.monitoring_card_title))
            Text(stringResource(phase.label()), style = MaterialTheme.typography.titleSmall)
            val unavailable = when {
                !hasProfile -> R.string.monitoring_select_profile
                !eligible || state.failure == MonitoringFailure.NO_ELIGIBLE_TARGETS -> R.string.monitoring_no_eligible
                else -> null
            }
            val failure = when (state.failure) {
                MonitoringFailure.START_NOT_ALLOWED -> R.string.monitoring_start_not_allowed
                MonitoringFailure.SERVICE_ERROR -> R.string.monitoring_service_failed
                else -> null
            }
            unavailable?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
            failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (phase == MonitoringPhase.INTERRUPTED) Text(stringResource(R.string.monitoring_interrupted_hint))
            if (phase == MonitoringPhase.RUNNING || phase == MonitoringPhase.PAUSED) {
                if (!state.notificationVisible) Text(stringResource(R.string.monitoring_notifications_hidden))
                val progress = state.progress
                when {
                    progress.network.knownOffline -> Text(stringResource(R.string.monitoring_network_absent))
                    progress.network.sessionId == null -> Text(stringResource(R.string.monitoring_network_unknown))
                }
                if (progress.skippedIntervals > 0) {
                    Text(stringResource(R.string.monitoring_missed_intervals, progress.skippedIntervals))
                }
                val reason = progress.lastRestricted?.label() ?: progress.lastSkip?.label()
                if (reason != null) {
                    Text(stringResource(R.string.monitoring_latest_restriction, stringResource(reason)))
                }
                progress.nextAllowedAt?.let {
                    Text(stringResource(R.string.monitoring_next_allowed, it.display()))
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small)) {
                when (phase) {
                    MonitoringPhase.IDLE, MonitoringPhase.INTERRUPTED -> {
                        actions.start?.let { start ->
                            Button(onClick = start, enabled = eligible) {
                                Text(stringResource(R.string.monitoring_action_start))
                            }
                        }
                        if (phase == MonitoringPhase.INTERRUPTED) {
                            OutlinedButton(onClick = actions.stop) {
                                Text(stringResource(R.string.monitoring_action_dismiss))
                            }
                        }
                    }
                    MonitoringPhase.RUNNING, MonitoringPhase.PAUSED -> {
                        if (phase == MonitoringPhase.RUNNING) {
                            OutlinedButton(onClick = actions.pause) { Text(stringResource(R.string.monitoring_action_pause)) }
                        } else {
                            Button(onClick = actions.resume) { Text(stringResource(R.string.monitoring_action_resume)) }
                        }
                        OutlinedButton(onClick = actions.stop) { Text(stringResource(R.string.monitoring_action_stop)) }
                    }
                    MonitoringPhase.STARTING -> {
                        OutlinedButton(onClick = actions.stop) { Text(stringResource(R.string.monitoring_action_stop)) }
                    }
                    MonitoringPhase.STOPPING -> Unit
                }
            }
        }
    }
}

private fun MonitoringPhase.label(): Int = when (this) {
    MonitoringPhase.IDLE -> R.string.monitoring_phase_idle
    MonitoringPhase.STARTING -> R.string.monitoring_phase_starting
    MonitoringPhase.RUNNING -> R.string.monitoring_phase_running
    MonitoringPhase.PAUSED -> R.string.monitoring_phase_paused
    MonitoringPhase.STOPPING -> R.string.monitoring_phase_stopping
    MonitoringPhase.INTERRUPTED -> R.string.monitoring_phase_interrupted
}
