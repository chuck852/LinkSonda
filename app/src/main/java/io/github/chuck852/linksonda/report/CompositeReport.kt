package io.github.chuck852.linksonda.report

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.CompositeComponent
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeServiceDependency
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.StageOutcome
import java.net.URI
import java.time.Duration
import java.time.Instant

enum class CompositeObservation { NO_RESPONSE, RESPONSE_ERROR, ANSWERED, NOT_CHECKED }

enum class CompositeChange { STOPPED_RESPONDING, RECOVERED }

data class CompositeComparison(
    val recordedAt: Instant,
    val observation: CompositeObservation,
    val httpStatus: Int?,
)

data class CompositeReportComponent(
    val component: CompositeComponent,
    val observation: CompositeObservation,
    val result: ProbeResult?,
    val omission: CompositeOmission?,
    val waiting: Boolean,
    val httpStatus: Int?,
    val noResponseStage: DiagnosticStage?,
    val comparison: CompositeComparison?,
    val change: CompositeChange?,
) {
    val measured: Boolean get() = observation != CompositeObservation.NOT_CHECKED
}

data class CompositeCoverage(
    val planned: Int,
    val processed: Int,
    val measured: Int,
    val measuredControlGroups: Int,
    val plannedControlGroups: Int,
    val missingGroups: List<String>,
)

data class CompositeServiceImpact(
    val dependency: CompositeServiceDependency,
    val failedAlternatives: List<List<CompositeReportComponent>>,
)

data class CompositeReport(
    val controls: List<CompositeReportComponent>,
    val resources: List<CompositeReportComponent>,
    val coverage: CompositeCoverage,
    val networkStatus: AggregateStatus,
    val freshness: ProbeFreshness,
    val possibleImpacts: List<CompositeServiceImpact>,
)

/** Age of an observation in a one-off report, independently of the monitoring interval. */
val compositeComparisonWindow: Duration = Duration.ofMinutes(30)

fun buildCompositeReport(run: CompositeRun, history: List<CompositeRun>, now: Instant): CompositeReport {
    val record = run.record
    val plan = record.plan
    val results = run.sessionResults()
    val omissions = record.unmeasured.associate { it.key to it.reason }
    val comparableHistory = if (record.state == CompositeRunState.COMPLETED) {
        history.asSequence()
            .filter { it.isEarlierComparableSession(run) }
            .flatMap { it.sessionResults().values.asSequence() }
            .filterIsInstance<ProbeResult.Completed>()
            .filter { it.classify() != CompositeObservation.NOT_CHECKED }
            .groupBy { it.context.probe }
    } else {
        emptyMap()
    }
    val rows = plan.components.map { component ->
        val omission = omissions[component.key]
        val result = results[component.key]
        val completed = result as? ProbeResult.Completed
        val observation = completed?.classify() ?: CompositeObservation.NOT_CHECKED
        val prior = completed?.takeIf { observation != CompositeObservation.NOT_CHECKED && it.recordedAt.isFreshAt(now) }
            ?.let { current ->
                comparableHistory[component.key].orEmpty()
                    .asSequence()
                    .filter { it.recordedAt < current.recordedAt && it.recordedAt.isFreshAt(current.recordedAt) }
                    .maxByOrNull { it.recordedAt }
                    ?.takeIf { current.hasComparableRoute(it) }
            }
        val priorObservation = prior?.classify()
        val change = when {
            observation == CompositeObservation.NO_RESPONSE && priorObservation == CompositeObservation.ANSWERED ->
                CompositeChange.STOPPED_RESPONDING
            observation == CompositeObservation.ANSWERED && priorObservation in failureObservations ->
                CompositeChange.RECOVERED
            else -> null
        }
        CompositeReportComponent(
            component = component,
            observation = observation,
            result = result,
            omission = omission,
            waiting = result == null && omission == null && record.state == CompositeRunState.RUNNING,
            httpStatus = completed?.httpStatus(),
            noResponseStage = completed?.terminalFailureStage()?.takeIf { observation == CompositeObservation.NO_RESPONSE },
            comparison = prior?.let { CompositeComparison(it.recordedAt, it.classify(), it.httpStatus()) },
            change = change,
        )
    }
    val ordered = if (record.state == CompositeRunState.RUNNING) rows else rows.sortedBy { it.observation }
    val controls = ordered.filter { it.component.networkControl }
    val resources = ordered.filterNot { it.component.networkControl }
    val planned = rows.filterNot {
        it.omission == CompositeOmission.DISABLED || it.omission == CompositeOmission.EXTENDED_ONLY ||
            it.omission == CompositeOmission.CONDITION_NOT_MET ||
            (plan.mode == CompositeRunMode.BASIC && it.component.extended)
    }
    val plannedControls = planned.filter { it.component.networkControl }
    val controlGroups = plannedControls.map { it.component.group }.distinct().size
    val measuredControlGroups = plannedControls.filter { it.measured }.map { it.component.group }.distinct().size
    val freshness = when {
        rows.none { it.measured } -> ProbeFreshness.MISSING
        rows.any { it.measured && it.result?.recordedAt?.isFreshAt(now) == true } -> ProbeFreshness.FRESH
        else -> ProbeFreshness.STALE
    }
    val freshControls = plannedControls.filter { it.result?.recordedAt?.isFreshAt(now) == true && it.measured }
    val answeredControls = freshControls.count { it.observation == CompositeObservation.ANSWERED }
    val networkStatus = when {
        freshControls.isEmpty() -> AggregateStatus.UNKNOWN
        freshControls.size < plannedControls.size || plan.missingGroups.isNotEmpty() -> AggregateStatus.PARTIAL
        answeredControls == plannedControls.size -> AggregateStatus.AVAILABLE
        freshControls.any { it.observation == CompositeObservation.RESPONSE_ERROR } -> AggregateStatus.PARTIAL
        answeredControls == 0 -> AggregateStatus.UNAVAILABLE
        else -> AggregateStatus.PARTIAL
    }
    return CompositeReport(
        controls = controls,
        resources = resources,
        coverage = CompositeCoverage(
            planned = planned.size,
            processed = planned.count { !it.waiting },
            measured = planned.count { it.measured },
            measuredControlGroups = measuredControlGroups,
            plannedControlGroups = controlGroups,
            missingGroups = plan.missingGroups,
        ),
        networkStatus = networkStatus,
        freshness = freshness,
        possibleImpacts = if (record.state == CompositeRunState.COMPLETED) possibleImpacts(plan.services, rows, now) else emptyList(),
    )
}

private val failureObservations = setOf(CompositeObservation.NO_RESPONSE, CompositeObservation.RESPONSE_ERROR)

private fun CompositeRun.sessionResults(): Map<ProbeKey, ProbeResult> {
    val session = record.session
    val keys = record.plan.components.mapTo(hashSetOf()) { it.key }
    return results.asSequence()
        .filter {
            it.diagnosticSession == session && it.context.probe in keys &&
                it.recordedAt >= session.startedAt && (record.finishedAt?.let { finished -> it.recordedAt <= finished } ?: true)
        }
        .groupBy { it.context.probe }
        .mapValues { (_, entries) -> entries.maxBy { it.recordedAt } }
}

private fun CompositeRun.isEarlierComparableSession(current: CompositeRun): Boolean {
    val old = record.session
    val new = current.record.session
    val finished = record.finishedAt ?: return false
    return record.state == CompositeRunState.COMPLETED && old.id != new.id &&
        old.startedAt < new.startedAt && finished in old.startedAt..new.startedAt &&
        finished.isFreshAt(new.startedAt) && old.isComparableTo(new)
}

private fun DiagnosticSession.isComparableTo(other: DiagnosticSession): Boolean {
    val observed = network ?: return false
    val candidate = other.network ?: return false
    return point == other.point && profileId == other.profileId && profileVersion == other.profileVersion &&
        catalogVersion == other.catalogVersion && mode == other.mode &&
        networkSessionId != null && networkSessionId == other.networkSessionId &&
        observed.copy(capturedAt = candidate.capturedAt) == candidate
}

private fun Instant.isFreshAt(reference: Instant): Boolean =
    this <= reference && Duration.between(this, reference) <= compositeComparisonWindow

/** DNS answer sets are evidence, not an identity for the route the connection actually used. */
private fun ProbeResult.Completed.hasComparableRoute(prior: ProbeResult.Completed): Boolean {
    val peer = diagnosticFacts?.peers?.lastOrNull()
    val priorPeer = prior.diagnosticFacts?.peers?.lastOrNull()
    val family = peer?.family ?: observations.connectedIpFamily
    val priorFamily = priorPeer?.family ?: prior.observations.connectedIpFamily
    return (family == null || priorFamily == null || family == priorFamily) &&
        (peer == null || priorPeer == null || (
            peer.ip == priorPeer.ip && peer.port == priorPeer.port &&
                peer.viaProxy == priorPeer.viaProxy && peer.transport == priorPeer.transport
            ))
}

private fun ProbeResult.Completed.httpStatus(): Int? =
    observations.http?.statusCode ?: diagnosticFacts?.http?.lastOrNull()?.statusCode

private fun ProbeResult.Completed.terminalFailureStage(): DiagnosticStage? =
    diagnosticFacts?.stages?.lastOrNull()?.takeIf {
        it.outcome == StageOutcome.FAILED || it.outcome == StageOutcome.INTERRUPTED
    }?.stage

private fun ProbeResult.Completed.classify(): CompositeObservation {
    val result = outcome
    if (diagnosticFacts?.interruption != null ||
        (result is ProbeOutcome.Inconclusive && result.reason != InconclusiveReason.BACKGROUND_REDIRECT_BLOCKED)
    ) {
        return CompositeObservation.NOT_CHECKED
    }
    val code = httpStatus()
    if ((code != null && code >= 400) || observations.http?.bodyMarkerMatched == false) return CompositeObservation.RESPONSE_ERROR
    if (result == ProbeOutcome.Matched) return CompositeObservation.ANSWERED
    // A redirect is still shown in the details when the following connection never answered.
    val redirectWithSubsequentFailure = code != null && code in 300..399 && result is ProbeOutcome.Failed &&
        diagnosticFacts?.redirects?.isNotEmpty() == true && terminalFailureStage() != null
    val lastStage = diagnosticFacts?.stages?.lastOrNull()
    val dnsReply = observations.dns?.responseCode != null ||
        (lastStage?.stage == DiagnosticStage.DNS && lastStage.outcome == StageOutcome.RESPONSE)
    if ((code != null && !redirectWithSubsequentFailure) || dnsReply || (observations.icmp?.receivedReplies ?: 0) > 0
    ) {
        return CompositeObservation.RESPONSE_ERROR
    }
    return when (result) {
        is ProbeOutcome.Failed -> when (result.reason) {
            FailureReason.UNEXPECTED_RESPONSE, FailureReason.UNEXPECTED_HTTP_STATUS,
            FailureReason.UNEXPECTED_DNS_RESPONSE_CODE -> CompositeObservation.RESPONSE_ERROR
            else -> CompositeObservation.NO_RESPONSE
        }
        else -> CompositeObservation.NOT_CHECKED
    }
}

private fun possibleImpacts(
    dependencies: List<CompositeServiceDependency>,
    rows: List<CompositeReportComponent>,
    now: Instant,
): List<CompositeServiceImpact> {
    val observed = rows.associateBy { it.component.key }
    return dependencies.mapNotNull { dependency ->
        if (dependency.service.isBlank() || !dependency.sourceUrl.isDocumentationLink() ||
            dependency.alternatives.isEmpty() || dependency.alternatives.any { it.isEmpty() }
        ) return@mapNotNull null
        val failedPerAlternative = dependency.alternatives.map { alternative ->
            alternative.mapNotNull(observed::get).filter {
                val result = it.result as? ProbeResult.Completed
                it.observation in failureObservations && result != null && result.outcome is ProbeOutcome.Failed &&
                    result.recordedAt.isFreshAt(now)
            }
        }
        if (failedPerAlternative.any { it.isEmpty() }) return@mapNotNull null
        CompositeServiceImpact(dependency, failedPerAlternative)
    }
}

private fun String.isDocumentationLink(): Boolean = runCatching {
    val uri = URI(this)
    uri.scheme.equals("https", ignoreCase = true) && uri.host != null && uri.rawUserInfo == null
}.getOrDefault(false)
