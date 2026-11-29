package io.github.chuck852.linksonda.domain

import io.github.chuck852.linksonda.domain.ProbeFreshness.FRESH
import io.github.chuck852.linksonda.domain.ProbeFreshness.MISSING
import io.github.chuck852.linksonda.domain.ProbeFreshness.STALE
import io.github.chuck852.linksonda.domain.ProbeLifecycle.IDLE
import io.github.chuck852.linksonda.domain.ProbeLifecycle.RUNNING
import io.github.chuck852.linksonda.domain.ProbeStatus.DOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.PENDING
import io.github.chuck852.linksonda.domain.ProbeStatus.UNKNOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.UP
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeStatusContextTest {
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val probe = ProbeKey(ProbeId("https-check"), ProbeRevision(1))
    private val wifi = ProbeContext(probe, NetworkId("wifi"))
    private val mobile = ProbeContext(probe, NetworkId("mobile"))
    private val thresholds = AlertThresholds(consecutiveFailures = 3, consecutiveSuccesses = 2)

    @Test
    fun networkSwitchClearsStateWhileRetainingTheReplayBoundary() {
        val wifiFailure = failure(1, 0)
        val delayedWifiFailure = failure(2, 1)
        val mobileMatch = completed(3, 2, ProbeOutcome.Matched, context = mobile)
        val newWifiFailure = failure(4, 4)
        val offline = ProbeContext(probe, null)
        val offlineSkip = skipped(5, 5, reason = SkipReason.NO_NETWORK, context = offline)
        val revised = wifi.copy(probe = probe.copy(revision = ProbeRevision(2)))
        val revisedMatch = completed(1, 6, ProbeOutcome.Matched, context = revised)

        verify(
            Step("first Wi-Fi failure", 0, PENDING, FRESH, wifiFailure, lastCompleted = wifiFailure),
            Step("late Wi-Fi result on mobile", 1, UNKNOWN, MISSING, delayedWifiFailure, context = mobile),
            Step("mobile matches", 2, UP, FRESH, mobileMatch, context = mobile, lastCompleted = mobileMatch, confirmed = UP),
            Step("return to Wi-Fi and replay", 3, UNKNOWN, MISSING, wifiFailure),
            Step("fresh Wi-Fi sequence starts again", 4, PENDING, FRESH, newWifiFailure, lastCompleted = newWifiFailure),
            Step("networkless skip", 5, UNKNOWN, MISSING, offlineSkip, context = offline, lastSkipped = offlineSkip),
            Step("revised check has its own cursor", 6, UP, FRESH, revisedMatch, context = revised, lastCompleted = revisedMatch, confirmed = UP),
        )
    }

    @Test
    fun observationFromAnotherRevisionDoesNotAdvanceTheCurrentCursor() {
        val match = completed(1, 0, ProbeOutcome.Matched)
        val otherRevision = wifi.copy(probe = probe.copy(revision = ProbeRevision(2)))
        val otherFailure = completed(100, 1, ProbeOutcome.Failed(FailureReason.TLS), context = otherRevision)
        val currentFailure = failure(2, 2)

        verify(
            Step("current revision matches", 0, UP, FRESH, match, lastCompleted = match, confirmed = UP),
            Step("future revision arrives independently", 1, UP, FRESH, otherFailure, lastCompleted = match, confirmed = UP),
            Step("current revision records its own failure", 2, PENDING, FRESH, currentFailure, lastCompleted = currentFailure, confirmed = UP),
        )
    }

    @Test
    fun expiryUsesConclusiveEvidenceAgeAndStartsANewFailureStreak() {
        val expiredFailure = failure(1, -11)
        val firstFailure = failure(2, 0)
        val secondFailure = failure(3, 1)
        val restricted = completed(4, 11, ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED))
        val laterFailure = failure(5, 12)

        verify(
            Step(
                "initial stale failure only supplies raw facts", 0, UNKNOWN, STALE, expiredFailure,
                lastCompleted = expiredFailure, resultFreshness = STALE,
            ),
            Step("first failure", 0, PENDING, FRESH, firstFailure, lastCompleted = firstFailure),
            Step("second failure", 1, PENDING, FRESH, secondFailure, lastCompleted = secondFailure),
            Step("exact evidence freshness boundary", 11, PENDING, FRESH, restricted, lastCompleted = restricted),
            Step("raw result still fresh after evidence expires", 12, UNKNOWN, STALE, lastCompleted = restricted),
            Step("failure after expiry starts a new streak", 12, PENDING, FRESH, laterFailure, lastCompleted = laterFailure),
            Step("raw failure also becomes stale", 23, UNKNOWN, STALE, lastCompleted = laterFailure, resultFreshness = STALE),
        )
    }

    @Test
    fun nondeterminateResultsPreserveFactsAndDoNotAlterFailureOrRecoveryStreaks() {
        val initialSkip = skipped(1, 0)
        val restricted = completed(
            2,
            1,
            ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED, at(8)),
            observations = ProbeObservations(http = HttpObservation(429)),
        )
        val firstFailure = failure(3, 2)
        val interleavedSkip = skipped(4, 3)
        val inconclusive = completed(5, 4, ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED))
        val secondFailure = failure(6, 5)
        val thirdFailure = failure(7, 6)
        val firstMatch = completed(8, 7, ProbeOutcome.Matched)
        val recoverySkip = skipped(9, 8)
        val secondMatch = completed(10, 9, ProbeOutcome.Matched)

        verify(
            Step("skip without evidence", 0, UNKNOWN, MISSING, initialSkip, lastSkipped = initialSkip),
            Step("restriction alone supplies raw facts", 1, UNKNOWN, MISSING, restricted, lastCompleted = restricted, lastSkipped = initialSkip),
            Step("first conclusive failure", 2, PENDING, FRESH, firstFailure, lastCompleted = firstFailure, lastSkipped = initialSkip),
            Step("interleaved skip", 3, PENDING, FRESH, interleavedSkip, lastCompleted = firstFailure, lastSkipped = interleavedSkip),
            Step("inconclusive completion", 4, PENDING, FRESH, inconclusive, lastCompleted = inconclusive, lastSkipped = interleavedSkip),
            Step("second conclusive failure", 5, PENDING, FRESH, secondFailure, lastCompleted = secondFailure, lastSkipped = interleavedSkip),
            Step("third conclusive failure", 6, DOWN, FRESH, thirdFailure, lastCompleted = thirdFailure, lastSkipped = interleavedSkip, confirmed = DOWN),
            Step("first recovery success", 7, DOWN, FRESH, firstMatch, lastCompleted = firstMatch, lastSkipped = interleavedSkip, confirmed = DOWN),
            Step("skip between recovery successes", 8, DOWN, FRESH, recoverySkip, lastCompleted = firstMatch, lastSkipped = recoverySkip, confirmed = DOWN),
            Step("second recovery success", 9, UP, FRESH, secondMatch, lastCompleted = secondMatch, lastSkipped = recoverySkip, confirmed = UP, recovered = true),
        )
    }

    @Test
    fun disablingKeepsRawResultsAndReenablingRequiresNewEvidence() {
        val firstFailure = failure(1, 0)
        val secondFailure = failure(2, 1)
        val lateFailure = failure(3, 3)
        val newFailure = failure(4, 5)

        verify(
            Step("first failure", 0, PENDING, FRESH, firstFailure, lastCompleted = firstFailure),
            Step("second failure", 1, PENDING, FRESH, secondFailure, lastCompleted = secondFailure),
            Step("disabled while running", 2, UNKNOWN, MISSING, lastCompleted = secondFailure, enabled = false, lifecycle = RUNNING),
            Step("accept disabled in-flight result as raw history", 3, UNKNOWN, MISSING, lateFailure, lastCompleted = lateFailure, enabled = false),
            Step("reenable and replay the disabled result", 4, UNKNOWN, MISSING, lateFailure, lastCompleted = lateFailure),
            Step("next failure starts again below the threshold", 5, PENDING, FRESH, newFailure, lastCompleted = newFailure),
        )
    }

    @Test
    fun sequenceOrdersDuplicatesAndAllowsDistinctResultsAtTheSameInstant() {
        val firstFailure = failure(1, 0)
        val distinctSameTime = completed(3, 0, ProbeOutcome.Failed(FailureReason.REFUSED))
        val lateSequence = failure(2, 1)
        val olderTimestamp = failure(5, -1)
        val skippedSequence = failure(4, 3)
        val futureFailure = failure(6, 10)

        verify(
            Step("first sequence", 0, PENDING, FRESH, firstFailure, lastCompleted = firstFailure),
            Step("reconstructed duplicate", 1, PENDING, FRESH, ProbeStatusObservation(1, firstFailure.result), lastCompleted = firstFailure),
            Step("distinct sequence at the same instant", 1, PENDING, FRESH, distinctSameTime, lastCompleted = distinctSameTime),
            Step("earlier sequence with a newer timestamp", 2, PENDING, FRESH, lateSequence, lastCompleted = distinctSameTime),
            Step("new sequence with an older timestamp", 3, PENDING, FRESH, olderTimestamp, lastCompleted = distinctSameTime),
            Step("older sequence after rejecting its successor's timestamp", 3, PENDING, FRESH, skippedSequence, lastCompleted = distinctSameTime),
            Step("future observation is not consumed", 4, PENDING, FRESH, futureFailure, lastCompleted = distinctSameTime),
            Step("same observation at its recorded time", 10, DOWN, FRESH, futureFailure, lastCompleted = futureFailure, confirmed = DOWN),
        )
    }

    private fun at(seconds: Long): Instant = start.plusSeconds(seconds)

    private fun failure(sequence: Long, seconds: Long) =
        completed(sequence, seconds, ProbeOutcome.Failed(FailureReason.DNS))

    private fun completed(
        sequence: Long,
        seconds: Long,
        outcome: ProbeOutcome,
        context: ProbeContext = wifi,
        observations: ProbeObservations = ProbeObservations(),
    ) = ProbeStatusObservation(
        sequence,
        ProbeResult.Completed(context, at(seconds), ProbeTiming(1.milliseconds), outcome, observations),
    )

    private fun skipped(
        sequence: Long,
        seconds: Long,
        reason: SkipReason = SkipReason.COOLDOWN,
        context: ProbeContext = wifi,
    ) = ProbeStatusObservation(sequence, ProbeResult.Skipped(context, at(seconds), reason))

    private fun verify(vararg steps: Step) {
        var previous: ProbeStatusReduction? = null
        for (step in steps) {
            val context = step.context ?: wifi
            val next = reduceProbeStatus(
                previous = previous,
                context = context,
                thresholds = thresholds,
                now = at(step.seconds),
                freshFor = 10.seconds,
                enabled = step.enabled,
                lifecycle = step.lifecycle,
                observation = step.observation,
            )
            val expected = ProbeState(
                context = context,
                status = step.status,
                lifecycle = step.lifecycle,
                freshness = step.resultFreshness,
                lastCompleted = step.lastCompleted?.result as ProbeResult.Completed?,
                lastSkipped = step.lastSkipped?.result as ProbeResult.Skipped?,
            )
            assertEquals(step.label, expected, next.state)
            assertEquals(step.label, step.confirmed, next.confirmedStatus)
            assertEquals(step.label, step.evidenceFreshness, next.evidenceFreshness)
            assertEquals(step.label, step.recovered, next.recovery != null)
            previous = next
        }
    }

    private data class Step(
        val label: String,
        val seconds: Long,
        val status: ProbeStatus,
        val evidenceFreshness: ProbeFreshness,
        val observation: ProbeStatusObservation? = null,
        val context: ProbeContext? = null,
        val lastCompleted: ProbeStatusObservation? = null,
        val lastSkipped: ProbeStatusObservation? = null,
        val resultFreshness: ProbeFreshness = if (lastCompleted == null) MISSING else FRESH,
        val confirmed: ProbeStatus = UNKNOWN,
        val enabled: Boolean = true,
        val lifecycle: ProbeLifecycle = IDLE,
        val recovered: Boolean = false,
    )
}
