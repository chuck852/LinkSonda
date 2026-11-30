package io.github.chuck852.linksonda.ui.report

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.CertificateFailure
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.StageOutcome
import io.github.chuck852.linksonda.report.CompositeChange
import io.github.chuck852.linksonda.report.CompositeObservation
import io.github.chuck852.linksonda.report.CompositeReport
import io.github.chuck852.linksonda.report.CompositeReportComponent
import io.github.chuck852.linksonda.report.CompositeServiceImpact
import io.github.chuck852.linksonda.report.buildCompositeReport
import io.github.chuck852.linksonda.ui.checks.display
import io.github.chuck852.linksonda.ui.checks.label
import io.github.chuck852.linksonda.ui.components.Disclosure
import io.github.chuck852.linksonda.ui.components.LabeledValue
import io.github.chuck852.linksonda.ui.components.SectionHeader
import io.github.chuck852.linksonda.ui.overview.NetworkContextValues
import io.github.chuck852.linksonda.ui.overview.networkText
import io.github.chuck852.linksonda.ui.overview.networkUiSummary
import io.github.chuck852.linksonda.ui.profiles.compositeCoverageGroupLabel
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun CompositeReportScreen(
    run: CompositeRun,
    history: List<CompositeRun>,
    now: Instant,
    onRepeat: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    val report = remember(run, history, now) { buildCompositeReport(run, history, now) }
    val running = run.record.state == CompositeRunState.RUNNING
    Column(modifier.fillMaxSize()) {
        val action = if (running) onCancel else onRepeat
        if (action != null) {
            Button(
                onClick = action,
                modifier = Modifier.fillMaxWidth().padding(horizontal = LinkSondaSpacing.screen),
            ) {
                Text(stringResource(if (running) R.string.overview_cancel_check else R.string.composite_report_repeat))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            item("run") { RunSummary(run, report) }
            componentSection(R.string.overview_network_resources, "control", report.controls)
            componentSection(R.string.overview_other_resources, "resource", report.resources)
            if (report.possibleImpacts.isNotEmpty()) {
                item("impacts") { SectionHeader(stringResource(R.string.composite_report_service_impacts)) }
                items(report.possibleImpacts) { ServiceImpact(it) }
            }
            item("run-details") {
                Disclosure(title = stringResource(R.string.composite_report_run_details)) {
                    RunDetails(run, report)
                }
            }
        }
    }
}

@Composable
private fun RunSummary(run: CompositeRun, report: CompositeReport) {
    val record = run.record
    val session = record.session
    val coverage = report.coverage
    val offline = (report.controls + report.resources).any {
        (it.result as? ProbeResult.Skipped)?.reason == SkipReason.NO_NETWORK
    }
    val network = networkText(networkUiSummary(session.network, knownOffline = offline))
    val point = when (session.point.origin) {
        MeasurementOrigin.ANDROID -> stringResource(R.string.overview_measurement_point_android, network)
        MeasurementOrigin.SSH_HOST -> stringResource(R.string.composite_report_point_ssh, session.point.id, network)
    }
    Column(verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall)) {
        SectionHeader(record.plan.profileName)
        Text(point, style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(
                R.string.composite_report_snapshot,
                stringResource(record.plan.mode.label()),
                session.startedAt.display(),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.composite_report_run_status, stringResource(record.state.label()), stringResource(report.freshness.label())),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.composite_report_coverage, coverage.processed, coverage.planned, coverage.measured),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (coverage.plannedControlGroups > 0) {
            Text(
                stringResource(R.string.composite_report_group_coverage, coverage.measuredControlGroups, coverage.plannedControlGroups),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (coverage.missingGroups.isNotEmpty()) {
            val missing = coverage.missingGroups.map { compositeCoverageGroupLabel(it) }.joinToString()
            Text(
                stringResource(R.string.composite_report_coverage_gaps, missing),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (record.state == CompositeRunState.RUNNING && coverage.planned > 0) {
            LinearProgressIndicator(
                progress = { coverage.processed.toFloat() / coverage.planned },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun LazyListScope.componentSection(
    @StringRes heading: Int,
    sectionKey: String,
    components: List<CompositeReportComponent>,
) {
    if (components.isEmpty()) return
    item("$sectionKey-heading") { SectionHeader(stringResource(heading)) }
    items(
        components,
        key = { "$sectionKey/${it.component.key.id.value}/${it.component.key.revision.value}" },
    ) { entry ->
        Disclosure(
            title = entry.component.name,
            summary = observationText(entry),
            showError = entry.observation == CompositeObservation.NO_RESPONSE || entry.observation == CompositeObservation.RESPONSE_ERROR,
        ) { ComponentDetails(entry) }
    }
}

@Composable
private fun observationText(row: CompositeReportComponent): String {
    val label = stringResource(
        if (row.observation == CompositeObservation.NO_RESPONSE && row.change == null) {
            R.string.composite_report_no_response_current
        } else {
            row.observation.label()
        },
    )
    val status = row.httpStatus
    val reason = if (row.observation == CompositeObservation.NO_RESPONSE) {
        row.noResponseStage?.let { stringResource(it.label()) }
            ?: ((row.result as? ProbeResult.Completed)?.outcome as? ProbeOutcome.Failed)?.let { stringResource(it.reason.label()) }
    } else if (row.observation == CompositeObservation.NOT_CHECKED) {
        incompleteReason(row)
    } else {
        null
    }
    val observed = when {
        status != null && row.observation in setOf(CompositeObservation.ANSWERED, CompositeObservation.RESPONSE_ERROR) ->
            stringResource(R.string.observed_http_response, label, status)
        reason != null -> stringResource(R.string.observed_failure_reason, label, reason)
        else -> label
    }
    return row.change?.let { stringResource(R.string.observed_failure_reason, stringResource(it.label()), observed) } ?: observed
}

@Composable
private fun incompleteReason(row: CompositeReportComponent): String? {
    val result = row.result
    result?.diagnosticFacts?.interruption?.let { return stringResource(it.label()) }
    if (result is ProbeResult.Skipped) return stringResource(result.reason.label())
    val outcome = (result as? ProbeResult.Completed)?.outcome
    if (outcome is ProbeOutcome.Inconclusive) return stringResource(outcome.reason.label())
    if (row.waiting) return stringResource(R.string.composite_report_queued)
    return row.omission?.let { stringResource(it.label()) }
}

@Composable
private fun ComponentDetails(row: CompositeReportComponent) {
    DetailContent {
        row.component.group?.let { DetailValue(R.string.composite_report_group, it) }
        val result = row.result
        if (result == null) {
            Text(incompleteReason(row) ?: stringResource(R.string.composite_report_no_facts))
        } else {
            DetailValue(R.string.result_recorded_label, result.recordedAt.display())
            when (result) {
                is ProbeResult.Completed -> CompletedDetails(result)
                is ProbeResult.Skipped -> result.nextAllowedAt?.let {
                    DetailValue(R.string.result_next_allowed_label, it.display())
                }
            }
            CapturedFacts(result)
        }
        val comparison = row.comparison
        if (comparison != null) {
            val label = stringResource(comparison.observation.label())
            val previous = comparison.httpStatus?.let { stringResource(R.string.observed_http_response, label, it) } ?: label
            DetailValue(
                R.string.composite_report_previous,
                stringResource(R.string.observed_failure_reason, comparison.recordedAt.display(), previous),
            )
        } else if (row.measured) {
            Text(stringResource(R.string.composite_report_no_comparison), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun CompletedDetails(result: ProbeResult.Completed) {
    val outcome = when (val observed = result.outcome) {
        ProbeOutcome.Matched -> stringResource(R.string.result_matched)
        is ProbeOutcome.Failed -> stringResource(R.string.result_failed, stringResource(observed.reason.label()))
        is ProbeOutcome.Inconclusive -> stringResource(R.string.result_inconclusive, stringResource(observed.reason.label()))
        is ProbeOutcome.Restricted -> stringResource(R.string.result_restricted, stringResource(observed.reason.label()))
    }
    DetailValue(R.string.composite_report_application_outcome, outcome)
    (result.outcome as? ProbeOutcome.Restricted)?.retryAt?.let { DetailValue(R.string.result_retry_label, it.display()) }
    DetailValue(R.string.result_elapsed_label, result.timing.elapsed.display())
    result.observations.connectedIpFamily?.let { DetailValue(R.string.observation_connected_family, stringResource(it.label())) }
    result.observations.http?.bodyMarkerMatched?.let { matches ->
        val label = if (matches) R.string.value_matched else R.string.value_not_matched
        DetailValue(R.string.observation_body_marker, stringResource(label))
    }
    result.observations.icmp?.let { icmp ->
        DetailValue(R.string.observation_icmp_received, icmp.receivedReplies.toString())
    }
    result.timing.phases.toSortedMap().forEach { (phase, duration) ->
        DetailValue(phase.label(), duration.display())
    }
}

@Composable
private fun CapturedFacts(result: ProbeResult) {
    val facts = result.diagnosticFacts ?: return
    facts.stages.forEach { stage ->
        val label = stringResource(stage.outcome.label())
        val value = stage.failure?.let {
            stringResource(R.string.observed_failure_reason, label, stringResource(it.label()))
        } ?: label
        DetailValue(stage.stage.label(), value)
    }
    facts.http.forEach { reply ->
        DetailValue(
            R.string.observation_http_status,
            listOfNotNull(reply.statusCode.toString(), reply.protocol).joinToString(" · "),
        )
    }
    facts.dns.forEach { dns ->
        dns.responseCode?.let { DetailValue(R.string.observation_dns_rcode, it.toString()) }
        if (dns.answers.isNotEmpty()) {
            DetailValue(R.string.composite_report_dns_answers, dns.answers.joinToString("\n") { "${it.owner} · ${it.value}" })
        }
    }
    facts.systemResolutions.forEach { resolution ->
        if (resolution.addresses.isNotEmpty()) {
            DetailValue(R.string.composite_report_dns_answers, resolution.addresses.joinToString())
        }
    }
    facts.peers.distinctBy { it.ip to it.viaProxy }.forEach { peer ->
        DetailValue(if (peer.viaProxy) R.string.detail_proxy_peer else R.string.detail_remote_peer, peer.ip)
    }
    facts.tls.forEach { tls ->
        val negotiated = listOfNotNull(tls.version, tls.alpn).joinToString(" · ")
        if (negotiated.isNotEmpty()) DetailValue(R.string.protocol_tls_handshake, negotiated)
        tls.certificateFailure?.let {
            DetailValue(R.string.composite_report_certificate, stringResource(it.label()))
        }
    }
    facts.redirects.forEach { redirect ->
        DetailValue(
            R.string.composite_report_redirect,
            listOfNotNull(redirect.statusCode.toString(), redirect.destinationOrigin).joinToString(" · "),
        )
    }
}

@Composable
private fun ServiceImpact(impact: CompositeServiceImpact) {
    val handler = LocalUriHandler.current
    var linkUnavailable by remember(impact.dependency.sourceUrl) { mutableStateOf(false) }
    Disclosure(
        title = impact.dependency.service,
        summary = stringResource(R.string.composite_report_service_may_fail),
    ) {
        DetailContent {
            Text(stringResource(R.string.composite_report_dependency_failures), style = MaterialTheme.typography.bodyMedium)
            impact.failedAlternatives.forEachIndexed { index, alternative ->
                LabeledValue(
                    stringResource(R.string.composite_report_dependency_alternative, index + 1),
                    alternative.joinToString { it.component.name },
                )
            }
            TextButton(onClick = {
                linkUnavailable = runCatching { handler.openUri(impact.dependency.sourceUrl) }.isFailure
            }) { Text(stringResource(R.string.composite_report_dependency_source)) }
            if (linkUnavailable) Text(impact.dependency.sourceUrl)
        }
    }
}

@Composable
private fun RunDetails(run: CompositeRun, report: CompositeReport) {
    val record = run.record
    val cost = record.plan.cost
    val transfer = (report.controls + report.resources)
        .flatMap { it.result?.diagnosticFacts?.transfer.orEmpty() }
    DetailContent {
        NetworkContextValues(networkUiSummary(record.session.network))
        DetailValue(
            R.string.composite_report_plan_cost,
            stringResource(R.string.composite_report_plan_bounds, cost.attempts, cost.timeoutMillis.milliseconds.display(), cost.payloadBytes),
        )
        DetailValue(
            R.string.composite_report_budget_steps,
            stringResource(
                R.string.composite_report_budget_breakdown,
                cost.bootstrapAttempts,
                cost.fallbackAttempts,
                cost.redirectAttempts,
                cost.refinementAttempts,
            ),
        )
        if (transfer.isNotEmpty()) {
            DetailValue(
                R.string.composite_report_observed_bytes,
                stringResource(R.string.composite_report_transfer, transfer.sumOf { it.sentBytes }, transfer.sumOf { it.receivedBytes }),
            )
        }
    }
}

@Composable
private fun DetailContent(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(LinkSondaSpacing.screen),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        content = { content() },
    )
}

@Composable
private fun DetailValue(@StringRes label: Int, value: String) {
    LabeledValue(label = stringResource(label), value = value)
}

private fun CompositeRunMode.label(): Int = when (this) {
    CompositeRunMode.BASIC -> R.string.composite_report_basic
    CompositeRunMode.EXTENDED -> R.string.composite_report_extended
}

private fun CompositeRunState.label(): Int = when (this) {
    CompositeRunState.RUNNING -> R.string.composite_report_running
    CompositeRunState.COMPLETED -> R.string.composite_report_completed
    CompositeRunState.CANCELLED -> R.string.skip_cancelled
    CompositeRunState.NETWORK_CHANGED -> R.string.inconclusive_network_changed
    CompositeRunState.INTERRUPTED -> R.string.composite_report_interrupted
}

private fun CompositeObservation.label(): Int = when (this) {
    CompositeObservation.ANSWERED -> R.string.observed_answered
    CompositeObservation.RESPONSE_ERROR -> R.string.observed_response_error
    CompositeObservation.NO_RESPONSE -> R.string.observed_no_response
    CompositeObservation.NOT_CHECKED -> R.string.observed_not_checked
}

private fun CompositeChange.label(): Int = when (this) {
    CompositeChange.STOPPED_RESPONDING -> R.string.composite_report_stopped
    CompositeChange.RECOVERED -> R.string.composite_report_recovered
}

private fun CompositeOmission.label(): Int = when (this) {
    CompositeOmission.DISABLED -> R.string.probe_disabled
    CompositeOmission.EXTENDED_ONLY -> R.string.composite_report_extended_only
    CompositeOmission.PLAN_LIMIT -> R.string.composite_report_plan_limit
    CompositeOmission.CONDITION_NOT_MET -> R.string.composite_report_condition_not_met
    CompositeOmission.CANCELLED -> R.string.skip_cancelled
    CompositeOmission.NETWORK_CHANGED -> R.string.inconclusive_network_changed
    CompositeOmission.EXECUTOR_LOST -> R.string.composite_report_executor_lost
    CompositeOmission.BUSY -> R.string.composite_report_busy
    CompositeOmission.ERROR -> R.string.composite_report_execution_error
}

private fun DiagnosticInterruption.label(): Int = when (this) {
    DiagnosticInterruption.NETWORK_CHANGED -> R.string.inconclusive_network_changed
    DiagnosticInterruption.CANCELLED -> R.string.skip_cancelled
    DiagnosticInterruption.CONTROL_CHANNEL_LOST -> R.string.composite_report_control_channel_lost
}

private fun DiagnosticStage.label(): Int = when (this) {
    DiagnosticStage.DNS -> ProbePhase.DNS.label()
    DiagnosticStage.CONNECT -> ProbePhase.TCP_CONNECT.label()
    DiagnosticStage.TLS -> ProbePhase.TLS_HANDSHAKE.label()
    DiagnosticStage.HTTP -> R.string.protocol_http
    DiagnosticStage.ICMP -> R.string.protocol_icmp
}

private fun StageOutcome.label(): Int = when (this) {
    StageOutcome.RESPONSE -> R.string.composite_report_stage_response
    StageOutcome.SUCCEEDED -> R.string.composite_report_stage_passed
    StageOutcome.FAILED -> R.string.composite_report_stage_failed
    StageOutcome.INTERRUPTED -> R.string.composite_report_interrupted
}

private fun CertificateFailure.label(): Int = when (this) {
    CertificateFailure.EXPIRED -> R.string.composite_report_certificate_expired
    CertificateFailure.NOT_YET_VALID -> R.string.composite_report_certificate_future
    CertificateFailure.TRUST_OR_VALIDATION -> R.string.composite_report_certificate_trust
    CertificateFailure.PEER_IDENTITY -> R.string.composite_report_certificate_name
}
