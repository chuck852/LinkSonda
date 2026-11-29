package io.github.chuck852.linksonda.domain

import io.github.chuck852.linksonda.domain.AggregateStatus.AVAILABLE
import io.github.chuck852.linksonda.domain.AggregateStatus.PARTIAL
import io.github.chuck852.linksonda.domain.AggregateStatus.UNAVAILABLE
import io.github.chuck852.linksonda.domain.ProbeFreshness.FRESH
import io.github.chuck852.linksonda.domain.ProbeFreshness.MISSING
import io.github.chuck852.linksonda.domain.ProbeFreshness.STALE
import io.github.chuck852.linksonda.domain.ProbeStatus.DOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.PENDING
import io.github.chuck852.linksonda.domain.ProbeStatus.UNKNOWN
import io.github.chuck852.linksonda.domain.ProbeStatus.UP
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeAggregationTest {
    private val up = ProbeAvailability(UP, FRESH)
    private val down = ProbeAvailability(DOWN, FRESH)
    private val missing = ProbeAvailability(UNKNOWN, MISSING)
    private val staleDown = ProbeAvailability(DOWN, STALE)

    @Test
    fun aggregatesOnlyFreshConfirmedEvidenceFromEnabledChecks() {
        val cases = listOf(
            Case("all up", listOf(up, up), AVAILABLE, FRESH, upCount = 2),
            Case("all down", listOf(down, down), UNAVAILABLE, FRESH, downCount = 2),
            Case("both outcomes", listOf(up, down), PARTIAL, FRESH, upCount = 1, downCount = 1),
            Case("up and missing", listOf(up, missing), PARTIAL, MISSING, upCount = 1, unknownCount = 1),
            Case("down and stale", listOf(down, staleDown), PARTIAL, STALE, downCount = 1, unknownCount = 1),
            Case("only stale", listOf(staleDown), AggregateStatus.UNKNOWN, STALE, unknownCount = 1),
            Case("only missing", listOf(missing), AggregateStatus.UNKNOWN, MISSING, unknownCount = 1),
            Case(
                "fresh evidence below first confirmation threshold",
                listOf(ProbeAvailability(UNKNOWN, FRESH)),
                AggregateStatus.UNKNOWN,
                FRESH,
                unknownCount = 1,
            ),
            Case("disabled excluded", listOf(up, down.copy(enabled = false)), AVAILABLE, FRESH, upCount = 1),
            Case("all disabled", listOf(up.copy(enabled = false)), AggregateStatus.UNKNOWN, MISSING),
            Case("no checks", emptyList(), AggregateStatus.UNKNOWN, MISSING),
        )

        cases.forEach { case ->
            val summary = aggregateProbeAvailability(case.probes)
            assertEquals(case.label, case.status, summary.status)
            assertEquals(case.label, case.freshness, summary.evidenceFreshness)
            assertEquals(case.label, case.probes.count { it.enabled }, summary.enabledCount)
            assertEquals(case.label, case.upCount, summary.upCount)
            assertEquals(case.label, case.downCount, summary.downCount)
            assertEquals(case.label, case.unknownCount, summary.unknownCount)
        }
    }

    @Test
    fun pendingFailureKeepsConfirmationWhileFreshRawRestrictionDoesNotRestoreExpiredEvidence() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val context = ProbeContext(ProbeKey(ProbeId("https"), ProbeRevision(1)), NetworkId("wifi"))
        val thresholds = AlertThresholds(consecutiveFailures = 3, consecutiveSuccesses = 2)
        fun observation(sequence: Long, at: Instant, outcome: ProbeOutcome) = ProbeStatusObservation(
            sequence,
            ProbeResult.Completed(context, at, ProbeTiming(1.seconds), outcome),
        )
        val matched = reduceProbeStatus(
            null, context, thresholds, now, 60.seconds,
            observation = observation(1, now, ProbeOutcome.Matched),
        )
        val failure = reduceProbeStatus(
            matched, context, thresholds, now.plusSeconds(1), 60.seconds,
            observation = observation(2, now.plusSeconds(1), ProbeOutcome.Failed(FailureReason.HTTP)),
        )
        val restricted = reduceProbeStatus(
            failure, context, thresholds, now.plusSeconds(62), 60.seconds,
            observation = observation(3, now.plusSeconds(62), ProbeOutcome.Restricted(RestrictionReason.CHALLENGE)),
        )

        assertEquals(PENDING, failure.state.status)
        assertEquals(FRESH, restricted.state.freshness)
        assertEquals(
            AVAILABLE,
            aggregateProbeAvailability(listOf(ProbeAvailability(failure.confirmedStatus, failure.evidenceFreshness))).status,
        )
        val staleSummary = aggregateProbeAvailability(
            listOf(ProbeAvailability(restricted.confirmedStatus, restricted.evidenceFreshness)),
        )
        assertEquals(AggregateStatus.UNKNOWN, staleSummary.status)
        assertEquals(STALE, staleSummary.evidenceFreshness)
    }

    @Test
    fun sameScopeRulesApplyToIndependentGroupsAndProtocols() {
        val probes = listOf(
            ScopedProbe("A", ProbeProtocol.HTTPS, up),
            ScopedProbe("B", ProbeProtocol.HTTPS, down),
            ScopedProbe("A", ProbeProtocol.DNS_SYSTEM, up),
            ScopedProbe("B", ProbeProtocol.DNS_SYSTEM, missing),
            ScopedProbe("C", ProbeProtocol.ICMP, down.copy(enabled = false)),
        )

        val profile = aggregateProbeAvailability(probes.map { it.availability })
        val groups = probes.groupBy { it.group }.mapValues { (_, rows) ->
            aggregateProbeAvailability(rows.map { it.availability }).status
        }
        val protocols = probes.groupBy { it.protocol }.mapValues { (_, rows) ->
            aggregateProbeAvailability(rows.map { it.availability }).status
        }

        assertEquals(ProbeAvailabilitySummary(PARTIAL, 4, 2, 1, MISSING), profile)
        assertEquals(mapOf("A" to AVAILABLE, "B" to PARTIAL, "C" to AggregateStatus.UNKNOWN), groups)
        assertEquals(
            mapOf(ProbeProtocol.HTTPS to PARTIAL, ProbeProtocol.DNS_SYSTEM to PARTIAL, ProbeProtocol.ICMP to AggregateStatus.UNKNOWN),
            protocols,
        )
    }

    private data class Case(
        val label: String,
        val probes: List<ProbeAvailability>,
        val status: AggregateStatus,
        val freshness: ProbeFreshness,
        val upCount: Int = 0,
        val downCount: Int = 0,
        val unknownCount: Int = 0,
    )

    private data class ScopedProbe(val group: String, val protocol: ProbeProtocol, val availability: ProbeAvailability)
}
