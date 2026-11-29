package io.github.chuck852.linksonda.domain

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** A stable, increasing sequence in the observation stream for a probe revision. */
internal data class ProbeStatusObservation(val sequence: Long, val result: ProbeResult) {
    init { require(sequence > 0) }
}

internal data class ProbeRecovery(
    val context: ProbeContext,
    val recordedAt: Instant,
    val sequence: Long,
)

internal data class ProbeStatusReduction(
    val state: ProbeState,
    val confirmedStatus: ProbeStatus,
    val evidenceFreshness: ProbeFreshness,
    /** An event emitted by this reduction only. */
    val recovery: ProbeRecovery?,
    internal val lastSequence: Long,
    internal val lastEvidenceAt: Instant?,
    internal val failures: Int,
    internal val successes: Int,
)

/**
 * Reduces one probe revision's stream, using the selected network and explicit clock value.
 * Feed observations in sequence order. A tick can update freshness without an observation.
 */
internal fun reduceProbeStatus(
    previous: ProbeStatusReduction?,
    context: ProbeContext,
    thresholds: AlertThresholds,
    now: Instant,
    freshFor: Duration,
    enabled: Boolean = true,
    lifecycle: ProbeLifecycle = ProbeLifecycle.IDLE,
    observation: ProbeStatusObservation? = null,
): ProbeStatusReduction {
    require(freshFor.isFinite() && freshFor.isPositive())
    val window = freshFor.toJavaDuration()
    val sameContext = previous?.takeIf { it.state.context == context }
    var lastCompleted = sameContext?.state?.lastCompleted
    var lastSkipped = sameContext?.state?.lastSkipped
    var lastSequence = previous?.takeIf { it.state.context.probe == context.probe }?.lastSequence ?: 0L
    var evidenceAt = if (enabled) sameContext?.lastEvidenceAt else null
    var evidenceFreshness = freshness(evidenceAt, now, window)
    val freshPrevious = sameContext?.takeIf { evidenceFreshness == ProbeFreshness.FRESH }
    var confirmed = freshPrevious?.confirmedStatus ?: ProbeStatus.UNKNOWN
    var failures = freshPrevious?.failures ?: 0
    var successes = freshPrevious?.successes ?: 0
    var recovery: ProbeRecovery? = null

    val delivered = observation?.takeIf {
        it.sequence > lastSequence && it.result.context.probe == context.probe && it.result.recordedAt <= now
    }
    if (delivered != null) {
        // Carry the cursor across networks so replaying a delivered row cannot restart a series.
        lastSequence = delivered.sequence
    }
    val latestAt = listOfNotNull(lastCompleted?.recordedAt, lastSkipped?.recordedAt).maxOrNull()
    val result = delivered?.result?.takeIf {
        it.context == context && (latestAt == null || it.recordedAt >= latestAt)
    }
    when (result) {
        is ProbeResult.Completed -> lastCompleted = result
        is ProbeResult.Skipped -> lastSkipped = result
        null -> Unit
    }
    val completed = result as? ProbeResult.Completed
    val outcome = completed?.outcome
    if (enabled && completed != null && (outcome == ProbeOutcome.Matched || outcome is ProbeOutcome.Failed)) {
        evidenceAt = completed.recordedAt
        evidenceFreshness = freshness(evidenceAt, now, window)
        if (evidenceFreshness == ProbeFreshness.FRESH) {
            when (outcome) {
                ProbeOutcome.Matched -> {
                    failures = 0
                    if (confirmed == ProbeStatus.DOWN) {
                        successes++
                        if (successes >= thresholds.consecutiveSuccesses) {
                            confirmed = ProbeStatus.UP
                            successes = 0
                            recovery = ProbeRecovery(context, completed.recordedAt, lastSequence)
                        }
                    } else {
                        confirmed = ProbeStatus.UP
                    }
                }
                is ProbeOutcome.Failed -> {
                    successes = 0
                    if (confirmed != ProbeStatus.DOWN) {
                        failures++
                        if (failures >= thresholds.consecutiveFailures) {
                            confirmed = ProbeStatus.DOWN
                            failures = 0
                        }
                    }
                }
            }
        }
    }

    return ProbeStatusReduction(
        state = ProbeState(
            context = context,
            status = if (failures > 0) ProbeStatus.PENDING else confirmed,
            lifecycle = lifecycle,
            freshness = freshness(lastCompleted?.recordedAt, now, window),
            lastCompleted = lastCompleted,
            lastSkipped = lastSkipped,
        ),
        confirmedStatus = confirmed,
        evidenceFreshness = evidenceFreshness,
        recovery = recovery,
        lastSequence = lastSequence,
        lastEvidenceAt = evidenceAt,
        failures = failures,
        successes = successes,
    )
}

private fun freshness(recordedAt: Instant?, now: Instant, window: java.time.Duration): ProbeFreshness {
    if (recordedAt == null) return ProbeFreshness.MISSING
    val age = java.time.Duration.between(recordedAt, now)
    return if (!age.isNegative && age <= window) ProbeFreshness.FRESH else ProbeFreshness.STALE
}
