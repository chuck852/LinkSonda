package io.github.chuck852.linksonda.ui.checks

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.StageOutcome

internal enum class ObservedResult(val label: Int) {
    NO_RESPONSE(R.string.observed_no_response),
    RESPONSE_ERROR(R.string.observed_response_error),
    NOT_CHECKED(R.string.observed_not_checked),
    ANSWERED(R.string.observed_answered),
}

internal val ProbeListItem.observedResult: ObservedResult
    get() {
        val completed = lastCompleted
        return when {
            !isEnabled || latestSkipped != null || completed == null || freshness != ProbeFreshness.FRESH ->
                ObservedResult.NOT_CHECKED
            else -> completed.observedResult
        }
    }

internal val ProbeResult.Completed.observedResult: ObservedResult
    get() = when {
        diagnosticFacts?.interruption != null -> ObservedResult.NOT_CHECKED
        outcome is ProbeOutcome.Inconclusive && outcome.reason != InconclusiveReason.BACKGROUND_REDIRECT_BLOCKED ->
            ObservedResult.NOT_CHECKED
        observations.http?.let { it.statusCode >= 400 || it.bodyMarkerMatched == false } == true ->
            ObservedResult.RESPONSE_ERROR
        outcome == ProbeOutcome.Matched -> ObservedResult.ANSWERED
        observations.http != null || observations.dns?.responseCode != null ||
            (observations.icmp?.receivedReplies ?: 0) > 0 ->
            ObservedResult.RESPONSE_ERROR
        outcome is ProbeOutcome.Failed -> when (outcome.reason) {
            FailureReason.UNEXPECTED_RESPONSE, FailureReason.UNEXPECTED_HTTP_STATUS,
            FailureReason.UNEXPECTED_DNS_RESPONSE_CODE -> ObservedResult.RESPONSE_ERROR
            else -> ObservedResult.NO_RESPONSE
        }
        else -> ObservedResult.NOT_CHECKED
    }

internal val ProbeResult.Completed.noResponseStage: DiagnosticStage?
    get() = if (observedResult == ObservedResult.NO_RESPONSE) {
        diagnosticFacts?.stages?.lastOrNull()?.takeIf {
            it.outcome == StageOutcome.FAILED || it.outcome == StageOutcome.INTERRUPTED
        }?.stage
    } else {
        null
    }

@Composable
internal fun ProbeListItem.observedResultText(): String {
    if (!isEnabled) return stringResource(R.string.probe_disabled)
    latestSkipped?.let {
        return stringResource(R.string.result_skipped, stringResource(it.reason.label()))
    }
    if (freshness == ProbeFreshness.STALE) return stringResource(R.string.last_result_stale)
    return lastCompleted?.observedResultText() ?: stringResource(R.string.observed_not_checked)
}

@Composable
internal fun ProbeResult.Completed.observedResultText(): String {
    val category = observedResult
    val label = stringResource(category.label)
    val httpStatus = observations.http?.statusCode
    if (httpStatus != null && category != ObservedResult.NOT_CHECKED) return stringResource(R.string.observed_http_response, label, httpStatus)
    val failure = outcome as? ProbeOutcome.Failed
    if (failure != null && category == ObservedResult.NO_RESPONSE) {
        val reason = stringResource(failure.reason.label())
        val stage = noResponseStage
        return if (stage == null) {
            stringResource(R.string.observed_failure_reason, label, reason)
        } else {
            stringResource(R.string.observed_failure_stage, label, reason, stringResource(stage.label()))
        }
    }
    return label
}

private fun DiagnosticStage.label(): Int = when (this) {
    DiagnosticStage.DNS -> ProbePhase.DNS.label()
    DiagnosticStage.CONNECT -> ProbePhase.TCP_CONNECT.label()
    DiagnosticStage.TLS -> ProbePhase.TLS_HANDSHAKE.label()
    DiagnosticStage.HTTP -> R.string.protocol_http
    DiagnosticStage.ICMP -> R.string.protocol_icmp
}
