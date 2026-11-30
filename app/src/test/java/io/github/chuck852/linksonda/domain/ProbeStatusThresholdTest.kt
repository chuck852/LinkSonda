package io.github.chuck852.linksonda.domain

import io.github.chuck852.linksonda.domain.ProbeLifecycle.IDLE
import io.github.chuck852.linksonda.domain.ProbeLifecycle.PAUSED
import io.github.chuck852.linksonda.domain.ProbeLifecycle.RUNNING
import io.github.chuck852.linksonda.domain.ProbeStatus.DOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.PENDING
import io.github.chuck852.linksonda.domain.ProbeStatus.UNKNOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.UP
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeStatusThresholdTest {
    private val context = contextFor("check")
    private val start = Instant.parse("2026-11-29T12:00:00Z")
    private val thresholds = AlertThresholds(consecutiveFailures = 3, consecutiveSuccesses = 2)
    private val match = ProbeOutcome.Matched
    private val failure = ProbeOutcome.Failed(FailureReason.TIMEOUT)

    @Test
    fun failureAndRecoveryThresholdsKeepConfirmationSeparateFromPending() {
        assertTransitions(
            thresholds,
            listOf(
                Step("start", null, UNKNOWN, UNKNOWN),
                Step("first failure without confirmation", failure, PENDING, UNKNOWN),
                Step("first matched result", match, UP, UP),
                Step("first failure after UP", failure, PENDING, UP),
                Step("second failure", failure, PENDING, UP),
                Step("third failure confirms DOWN", failure, DOWN, DOWN),
                Step("first recovery success", match, DOWN, DOWN),
                Step("failure interrupts recovery", failure, DOWN, DOWN),
                Step("first success after interruption", match, DOWN, DOWN),
                Step("second success confirms recovery", match, UP, UP, recovered = true),
                Step("following success", match, UP, UP),
            ),
        )
    }

    @Test
    fun thresholdsAreConfigurableForEachDirection() {
        assertTransitions(
            AlertThresholds(consecutiveFailures = 1, consecutiveSuccesses = 1),
            listOf(
                Step("first failure confirms DOWN", failure, DOWN, DOWN),
                Step("first success confirms recovery", match, UP, UP, recovered = true),
            ),
        )
        assertTransitions(
            AlertThresholds(consecutiveFailures = 2, consecutiveSuccesses = 3),
            listOf(
                Step("first failure", failure, PENDING, UNKNOWN),
                Step("second failure confirms DOWN", failure, DOWN, DOWN),
                Step("first recovery success", match, DOWN, DOWN),
                Step("second recovery success", match, DOWN, DOWN),
                Step("third success confirms recovery", match, UP, UP, recovered = true),
            ),
        )
    }

    @Test
    fun runningAndPausedAreIndependentOfAvailability() {
        assertTransitions(
            thresholds,
            listOf(
                Step("running before any result", null, UNKNOWN, UNKNOWN, lifecycle = RUNNING),
                Step("matched while running", match, UP, UP, lifecycle = RUNNING),
                Step("pending while running", failure, PENDING, UP, lifecycle = RUNNING),
                Step("pending after pause", null, PENDING, UP, lifecycle = PAUSED),
                Step("second failure while running", failure, PENDING, UP, lifecycle = RUNNING),
                Step("down while running", failure, DOWN, DOWN, lifecycle = RUNNING),
                Step("down after the run finishes", null, DOWN, DOWN, lifecycle = IDLE),
            ),
        )
    }

    @Test
    fun replayingRecoveryObservationDoesNotRepeatTheEvent() {
        val single = AlertThresholds(consecutiveFailures = 1, consecutiveSuccesses = 1)
        val failed = observation(1, failure)
        val matched = observation(2, match)
        val down = reduce(null, failed.result.recordedAt, single, observation = failed)
        val recovered = reduce(down, matched.result.recordedAt, single, observation = matched)
        val replay = reduce(recovered, matched.result.recordedAt, single, observation = matched)

        assertEquals(matched.sequence, recovered.recovery?.sequence)
        assertEquals(recovered.state, replay.state)
        assertEquals(UP, replay.confirmedStatus)
        assertNull(replay.recovery)
    }

    @Test
    fun protocolFactsStayWithTheirOwnOutcomeAndProbe() {
        val dnsContext = contextFor("dns")
        val dns = observation(
            sequence = 1,
            outcome = ProbeOutcome.Failed(FailureReason.DNS),
            context = dnsContext,
        )
        val dnsResult = reduce(null, dns.result.recordedAt, thresholds, observation = dns, context = dnsContext)
        assertEquals(PENDING, dnsResult.state.status)
        assertEquals(dns.result, dnsResult.state.lastCompleted)

        val httpContext = contextFor("https")
        val httpThresholds = AlertThresholds(consecutiveFailures = 2, consecutiveSuccesses = 2)
        val unexpectedStatus = observation(
            sequence = 1,
            outcome = ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS),
            context = httpContext,
            facts = ProbeObservations(http = HttpObservation(500)),
        )
        val restricted = observation(
            sequence = 2,
            outcome = ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED),
            context = httpContext,
            facts = ProbeObservations(http = HttpObservation(503)),
        )
        val first = reduce(
            null, unexpectedStatus.result.recordedAt, httpThresholds,
            observation = unexpectedStatus, context = httpContext,
        )
        val second = reduce(
            first, restricted.result.recordedAt, httpThresholds,
            observation = restricted, context = httpContext,
        )
        assertEquals(PENDING, first.state.status)
        assertEquals(unexpectedStatus.result, first.state.lastCompleted)
        assertEquals(PENDING, second.state.status)
        assertEquals(UNKNOWN, second.confirmedStatus)
        assertEquals(restricted.result, second.state.lastCompleted)
        assertEquals(UP, reduce(null, start.plusSeconds(1), thresholds, observation = observation(1, match)).state.status)
    }

    private data class Step(
        val name: String,
        val outcome: ProbeOutcome?,
        val status: ProbeStatus,
        val confirmed: ProbeStatus,
        val recovered: Boolean = false,
        val lifecycle: ProbeLifecycle = IDLE,
    )

    private fun assertTransitions(thresholds: AlertThresholds, steps: List<Step>) {
        var previous: ProbeStatusReduction? = null
        for ((index, step) in steps.withIndex()) {
            val sequence = index + 1L
            val now = start.plusSeconds(sequence)
            val observed = step.outcome?.let { observation(sequence, it) }
            val current = reduce(previous, now, thresholds, step.lifecycle, observed)
            assertEquals(step.name, step.status, current.state.status)
            assertEquals(step.name, step.confirmed, current.confirmedStatus)
            assertEquals(step.name, step.lifecycle, current.state.lifecycle)
            if (step.recovered) {
                assertEquals(step.name, context, current.recovery?.context)
                assertEquals(step.name, now, current.recovery?.recordedAt)
                assertEquals(step.name, sequence, current.recovery?.sequence)
            } else {
                assertNull(step.name, current.recovery)
            }
            previous = current
        }
    }

    private fun reduce(
        previous: ProbeStatusReduction?,
        now: Instant,
        thresholds: AlertThresholds,
        lifecycle: ProbeLifecycle = IDLE,
        observation: ProbeStatusObservation? = null,
        context: ProbeContext = this.context,
    ): ProbeStatusReduction = reduceProbeStatus(
        previous = previous,
        context = context,
        thresholds = thresholds,
        now = now,
        freshFor = 60.seconds,
        lifecycle = lifecycle,
        observation = observation,
    )

    private fun observation(
        sequence: Long,
        outcome: ProbeOutcome,
        context: ProbeContext = this.context,
        facts: ProbeObservations = ProbeObservations(),
    ): ProbeStatusObservation = ProbeStatusObservation(
        sequence,
        ProbeResult.Completed(
            context = context,
            recordedAt = start.plusSeconds(sequence),
            timing = ProbeTiming(10.milliseconds),
            outcome = outcome,
            observations = facts,
        ),
    )

    private fun contextFor(id: String) = ProbeContext(ProbeKey(ProbeId(id), ProbeRevision(1)), NetworkId("wifi"))
}
