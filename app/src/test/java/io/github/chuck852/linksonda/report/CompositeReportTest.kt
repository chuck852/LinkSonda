package io.github.chuck852.linksonda.report

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.CertificateFailure
import io.github.chuck852.linksonda.domain.CompositeComponent
import io.github.chuck852.linksonda.domain.CompositeCost
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositePlan
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeServiceDependency
import io.github.chuck852.linksonda.domain.CompositeUnmeasured
import io.github.chuck852.linksonda.domain.DiagnosticFacts
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.DiagnosticSource
import io.github.chuck852.linksonda.domain.DiagnosticStage
import io.github.chuck852.linksonda.domain.DnsAnswerFact
import io.github.chuck852.linksonda.domain.DnsFact
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpObservation
import io.github.chuck852.linksonda.domain.HttpReplyFact
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeObservations
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRevision
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.RemotePeer
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.StageFact
import io.github.chuck852.linksonda.domain.StageOutcome
import io.github.chuck852.linksonda.domain.TlsFact
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeReportTest {
    @Test
    fun countsOnlyControlOutcomesInNetworkScopeAndKeepsOtherResources() {
        val record = record()
        val run = CompositeRun(record, listOf(
            record.completed(primary),
            record.completed(alternative),
            record.failure(owned),
        ))
        val report = run.report()
        assertEquals(AggregateStatus.AVAILABLE, report.networkStatus)
        assertEquals(listOf(primary.key, alternative.key), report.controls.map { it.component.key })
        assertEquals(CompositeObservation.NO_RESPONSE, report.resources.single().observation)
        assertEquals(2, report.coverage.measuredControlGroups)
        assertEquals(3, report.coverage.measured)

        val partialRun = run.copy(results = listOf(record.completed(primary), record.failure(alternative)))
        assertEquals(AggregateStatus.PARTIAL, partialRun.report().networkStatus)

        val captiveNetwork = requireNotNull(record.session.network).copy(validation = NetworkValidation.CAPTIVE_PORTAL)
        val captive = record.copy(session = record.session.copy(network = captiveNetwork))
        val captiveRun = CompositeRun(captive, listOf(captive.completed(primary)))
        assertEquals(CompositeObservation.ANSWERED, captiveRun.report().controls.first().observation)
        assertEquals(AggregateStatus.PARTIAL, captiveRun.report().networkStatus)
    }

    @Test
    fun noNetworkAndPolicySkipsDoNotBecomeFailuresOrMeasuredCoverage() {
        val base = record()
        val offline = base.copy(session = base.session.copy(network = null, networkSessionId = null))
        val records = listOf(
            ProbeResult.Skipped(
                ProbeContext(primary.key, null),
                offline.session.startedAt.plusSeconds(1),
                SkipReason.NO_NETWORK,
                diagnosticSession = offline.session,
            ),
        )
        val report = CompositeRun(offline, records).report()
        assertEquals(AggregateStatus.UNKNOWN, report.networkStatus)
        assertEquals(0, report.coverage.measured)
        assertEquals(ProbeFreshness.MISSING, report.freshness)
        assertTrue(report.controls.all { it.observation == CompositeObservation.NOT_CHECKED })

        for (reason in listOf(SkipReason.COOLDOWN, SkipReason.BUDGET, SkipReason.UNSUPPORTED, SkipReason.NOT_ALLOWED)) {
            val result = base.skip(primary, reason)
            val row = CompositeRun(base, listOf(result)).row()
            assertEquals(CompositeObservation.NOT_CHECKED, row.observation)
            assertEquals(reason, (row.result as ProbeResult.Skipped).reason)
            assertNull(row.change)
        }
    }

    @Test
    fun receivedHttpErrorsAndMismatchedMarkerRemainObservedResponses() {
        data class Sample(val code: Int, val outcome: ProbeOutcome, val marker: Boolean? = null)
        val samples = listOf(
            Sample(403, ProbeOutcome.Restricted(RestrictionReason.ACCESS_DENIED)),
            Sample(429, ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED)),
            Sample(503, ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS)),
            Sample(200, ProbeOutcome.Failed(FailureReason.UNEXPECTED_RESPONSE), marker = false),
        )
        for (sample in samples) {
            val record = record()
            val result = record.completed(
                primary,
                sample.outcome,
                facts = DiagnosticFacts(http = listOf(HttpReplyFact(sample.code, "http/1.1"))),
                observations = ProbeObservations(http = sample.marker?.let { HttpObservation(sample.code, it) }),
            )
            val row = CompositeRun(record, listOf(result)).row()
            assertEquals(CompositeObservation.RESPONSE_ERROR, row.observation)
            assertEquals(sample.code, row.httpStatus)
            assertNull(row.noResponseStage)
        }
    }

    @Test
    fun onlyHttpErrorsStillShowThatNetworkControlsResponded() {
        val original = record()
        val controls = listOf(primary, alternative, owned.copy(networkControl = true))
        val record = original.copy(plan = original.plan.copy(components = controls))
        val results = listOf(403, 429, 500).zip(controls).map { (code, component) ->
            record.completed(
                component,
                ProbeOutcome.Failed(FailureReason.UNEXPECTED_HTTP_STATUS),
                observations = ProbeObservations(http = HttpObservation(code)),
            )
        }
        val report = CompositeRun(record, results).report()
        assertEquals(AggregateStatus.PARTIAL, report.networkStatus)
        assertEquals(listOf(403, 429, 500), report.controls.map { it.httpStatus })
        assertTrue(report.controls.all { it.observation == CompositeObservation.RESPONSE_ERROR })
    }

    @Test
    fun timeoutAndCertificateFailureRetainActualStagesAndNoHttpCode() {
        val record = record()
        val timeout = record.failure(primary, stage = DiagnosticStage.HTTP)
        val failedTls = record.failure(alternative, stage = DiagnosticStage.TLS, reason = FailureReason.TLS).let {
            it.copy(
                diagnosticFacts = it.diagnosticFacts?.copy(
                    tls = listOf(TlsFact("fixture.test", certificateFailure = CertificateFailure.TRUST_OR_VALIDATION)),
                ),
            )
        }
        val controls = CompositeRun(record, listOf(timeout, failedTls)).report().controls
        assertTrue(controls.all { it.observation == CompositeObservation.NO_RESPONSE && it.httpStatus == null })
        assertEquals(listOf(DiagnosticStage.HTTP, DiagnosticStage.TLS), controls.map { it.noResponseStage })
        assertEquals(
            CertificateFailure.TRUST_OR_VALIDATION,
            controls.last().result?.diagnosticFacts?.tls?.single()?.certificateFailure,
        )
    }

    @Test
    fun transitionRequiresPreviousComparableSuccessAndRecoveryRequiresFailure() {
        val first = record(id = "first", at = start)
        val second = record(id = "second", at = start.plusSeconds(60))
        val third = record(id = "third", at = start.plusSeconds(120))
        val success = CompositeRun(first, listOf(first.completed(primary)))
        val failure = CompositeRun(second, listOf(second.failure(primary, stage = DiagnosticStage.DNS)))
        val recovery = CompositeRun(third, listOf(third.completed(primary)))

        assertNull(failure.row().change)
        val stopped = failure.row(listOf(success))
        assertEquals(CompositeChange.STOPPED_RESPONDING, stopped.change)
        assertEquals(first.session.startedAt.plusSeconds(1), stopped.comparison?.recordedAt)
        assertEquals(CompositeChange.RECOVERED, recovery.row(listOf(success, failure)).change)
        assertNull(recovery.row(listOf(success)).change)
    }

    @Test
    fun staleContextChangedAndUnrelatedSessionRowsDoNotCreateTransitions() {
        val first = record(id = "first", at = start)
        val second = record(id = "second", at = start.plusSeconds(40))
        val success = CompositeRun(first, listOf(first.completed(primary)))
        val failure = CompositeRun(second, listOf(second.failure(primary)))

        val staleNow = second.session.startedAt.plusSeconds(compositeComparisonWindow.seconds + 3)
        val stale = buildCompositeReport(failure, listOf(success), staleNow)
        assertEquals(ProbeFreshness.STALE, stale.freshness)
        assertEquals(AggregateStatus.UNKNOWN, stale.networkStatus)
        assertNull(stale.controls.first().change)

        val late = record(id = "late", at = start.plusSeconds(compositeComparisonWindow.seconds + 10))
        assertNull(CompositeRun(late, listOf(late.failure(primary))).row(listOf(success)).comparison)
        val edited = second.copy(session = second.session.copy(profileVersion = "edited"))
        assertNull(CompositeRun(edited, listOf(edited.failure(primary))).row(listOf(success)).change)
        val differentNetworkSession = second.copy(session = second.session.copy(networkSessionId = "other-session"))
        assertNull(CompositeRun(differentNetworkSession, listOf(differentNetworkSession.failure(primary))).row(listOf(success)).change)
        val overlapping = first.copy(finishedAt = second.session.startedAt.plusSeconds(2))
        assertNull(failure.row(listOf(CompositeRun(overlapping, success.results))).comparison)

        val injectedPoint = second.copy(session = second.session.copy(point = MeasurementPoint(MeasurementOrigin.SSH_HOST, "host")))
        val wrongPoints = CompositeRun(second, listOf(first.completed(primary), injectedPoint.completed(primary)))
        assertEquals(CompositeObservation.NOT_CHECKED, wrongPoints.row().observation)
    }

    @Test
    fun systemDnsFailureAndAnAlternativeResponseRemainSeparateFacts() {
        val record = record()
        val resolverFailure = record.failure(primary, stage = DiagnosticStage.DNS, reason = FailureReason.DNS)
        val resolverSuccess = record.completed(alternative, facts = DiagnosticFacts(
            dns = listOf(answer("192.0.2.50")),
        ))
        val report = CompositeRun(record, listOf(resolverFailure, resolverSuccess)).report()
        assertEquals(AggregateStatus.PARTIAL, report.networkStatus)
        assertEquals(CompositeObservation.NO_RESPONSE, report.controls.first().observation)
        assertEquals(CompositeObservation.ANSWERED, report.controls.last().observation)
        assertEquals("192.0.2.50", report.controls.last().result?.diagnosticFacts?.dns?.single()?.answers?.single()?.value)
    }

    @Test
    fun differentCdnDnsAnswersAreAllowedButKnownPeerChangesBreakComparison() {
        val first = record(id = "first", at = start)
        val second = record(id = "second", at = start.plusSeconds(60))
        val peer = RemotePeer("64:ff9b::c000:20a", IpFamily.IPV6, 443)
        val earlierResult = first.completed(primary, facts = DiagnosticFacts(
            dns = listOf(answer("192.0.2.10")),
            peers = listOf(peer),
        ))
        val after = second.failure(primary).let {
            it.copy(diagnosticFacts = requireNotNull(it.diagnosticFacts).copy(
                dns = listOf(answer("192.0.2.11")),
                peers = listOf(peer),
            ))
        }
        val history = listOf(CompositeRun(first, listOf(earlierResult)))
        assertEquals(CompositeChange.STOPPED_RESPONDING, CompositeRun(second, listOf(after)).row(history).change)

        val changedIp = after.copy(diagnosticFacts = requireNotNull(after.diagnosticFacts).copy(
            peers = listOf(peer.copy(ip = "64:ff9b::c000:20b")),
        ))
        assertNull(CompositeRun(second, listOf(changedIp)).row(history).comparison)
        val changedFamily = changedIp.copy(diagnosticFacts = requireNotNull(changedIp.diagnosticFacts).copy(
            peers = listOf(RemotePeer("192.0.2.11", IpFamily.IPV4, 443)),
        ))
        assertNull(CompositeRun(second, listOf(changedFamily)).row(history).comparison)
        val ipv4Only = second.copy(session = second.session.copy(
            network = requireNotNull(second.session.network).copy(ipFamilies = setOf(IpFamily.IPV4)),
        ))
        assertNull(CompositeRun(ipv4Only, listOf(ipv4Only.failure(primary))).row(history).comparison)
    }

    @Test
    fun losingTheControlChannelAndChangingNetworksPreservePartialFactsWithoutFalseTransitions() {
        val first = record(id = "first", at = start)
        val second = record(id = "second", at = start.plusSeconds(60))
        val success = CompositeRun(first, listOf(first.completed(primary)))
        for (state in listOf(CompositeRunState.CANCELLED, CompositeRunState.NETWORK_CHANGED, CompositeRunState.INTERRUPTED)) {
            val lost = second.copy(state = state)
            val lostResult = lost.completed(primary, ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED),
                facts = DiagnosticFacts(interruption = DiagnosticInterruption.CONTROL_CHANNEL_LOST))
            val run = CompositeRun(lost, listOf(lostResult, lost.completed(alternative)))
            val report = run.report(listOf(success))
            assertEquals(CompositeObservation.NOT_CHECKED, run.row().observation)
            assertEquals(1, report.coverage.measured)
            assertNull(run.row(listOf(success)).change)
            assertEquals(DiagnosticInterruption.CONTROL_CHANNEL_LOST, run.row().result?.diagnosticFacts?.interruption)
        }
        val remote = second.copy(session = second.session.copy(point = MeasurementPoint(MeasurementOrigin.SSH_HOST, "host")))
        val remoteFailure = CompositeRun(remote, listOf(remote.failure(primary)))
        assertEquals(CompositeObservation.NO_RESPONSE, remoteFailure.row().observation)
        assertNull(remoteFailure.row(listOf(success)).comparison)
    }

    @Test
    fun coverageSeparatesDisabledExtendedAndConditionalOperationsFromSkippedPlanMembers() {
        val record = record()
        val edited = record.copy(
            plan = record.plan.copy(
                components = listOf(primary, alternative.copy(extended = true), owned),
                missingGroups = listOf("ru-public-web"),
            ),
            unmeasured = listOf(
                CompositeUnmeasured(alternative.key, CompositeOmission.EXTENDED_ONLY),
                CompositeUnmeasured(owned.key, CompositeOmission.DISABLED),
            ),
        )
        val editedReport = CompositeRun(edited, listOf(edited.completed(primary))).report()
        assertEquals(1, editedReport.coverage.planned)
        assertEquals(listOf("ru-public-web"), editedReport.coverage.missingGroups)
        assertEquals(AggregateStatus.PARTIAL, editedReport.networkStatus)
        assertEquals(CompositeOmission.DISABLED, editedReport.resources.single().omission)
        val conditional = record.copy(unmeasured = listOf(CompositeUnmeasured(alternative.key, CompositeOmission.CONDITION_NOT_MET)))
        assertEquals(2, CompositeRun(conditional, listOf(conditional.completed(primary))).report().coverage.planned)
        val budget = record.copy(unmeasured = listOf(CompositeUnmeasured(alternative.key, CompositeOmission.PLAN_LIMIT)))
        assertEquals(3, CompositeRun(budget, listOf(budget.completed(primary))).report().coverage.planned)
        val running = record.copy(state = CompositeRunState.RUNNING, finishedAt = null)
        assertTrue(CompositeRun(running, emptyList()).row().waiting)
    }

    @Test
    fun serviceImpactRequiresExplicitSourceAndObservedFailureOfEveryAlternative() {
        val relationship = CompositeServiceDependency(
            "Documented web operation",
            "https://example.test/source",
            listOf(setOf(primary.key), setOf(alternative.key)),
        )
        val sample = record()
        val record = sample.copy(plan = sample.plan.copy(services = listOf(relationship)))
        val failed = record.failure(primary)
        val failedAlternative = record.failure(alternative)
        val both = CompositeRun(record, listOf(failed, failedAlternative)).report()
        assertEquals(relationship, both.possibleImpacts.single().dependency)
        assertEquals(listOf(primary.key, alternative.key), both.possibleImpacts.single().failedAlternatives.map { it.single().component.key })
        assertTrue(CompositeRun(record, listOf(failed, record.completed(alternative))).report().possibleImpacts.isEmpty())
        assertTrue(CompositeRun(record, listOf(failed)).report().possibleImpacts.isEmpty())
        assertTrue(CompositeRun(record, listOf(failed, record.skip(alternative, SkipReason.BUDGET))).report().possibleImpacts.isEmpty())
        assertTrue(CompositeRun(sample, listOf(sample.failure(primary), sample.failure(alternative))).report().possibleImpacts.isEmpty())

        val invalid = record.copy(plan = record.plan.copy(services = listOf(relationship.copy(sourceUrl = "file:///example"))))
        assertTrue(CompositeRun(invalid, listOf(failed, failedAlternative)).report().possibleImpacts.isEmpty())
    }

    private fun record(id: String = "run", at: Instant = start): CompositeRunRecord {
        val session = DiagnosticSession(
            id,
            at,
            MeasurementPoint(MeasurementOrigin.ANDROID, "phone"),
            ProfileId("profile"),
            "profile-v1",
            "catalog",
            NetworkSnapshot(
                NetworkId("wifi"),
                at,
                setOf(NetworkTransport.WIFI),
                setOf(IpFamily.IPV4, IpFamily.IPV6),
                NetworkValidation.VALIDATED,
            ),
            "network-session",
            ProbeMode.MANUAL,
        )
        return CompositeRunRecord(
            session,
            CompositePlan("Profile", CompositeRunMode.BASIC, listOf(primary, alternative, owned), CompositeCost(3, 15_000, 2_000)),
            CompositeRunState.COMPLETED,
            at.plusSeconds(5),
        )
    }

    private fun CompositeRunRecord.completed(
        component: CompositeComponent,
        outcome: ProbeOutcome = ProbeOutcome.Matched,
        facts: DiagnosticFacts = DiagnosticFacts(),
        observations: ProbeObservations = ProbeObservations(),
    ) = ProbeResult.Completed(
        ProbeContext(component.key, session.network?.id),
        session.startedAt.plusSeconds(1),
        ProbeTiming(10.milliseconds),
        outcome,
        observations,
        diagnosticSession = session,
        diagnosticFacts = facts,
    )

    private fun CompositeRunRecord.failure(
        component: CompositeComponent,
        stage: DiagnosticStage = DiagnosticStage.HTTP,
        reason: FailureReason = FailureReason.TIMEOUT,
    ) = completed(component, ProbeOutcome.Failed(reason), DiagnosticFacts(stages = listOf(StageFact(
        stage, StageOutcome.FAILED, DiagnosticSource.SOCKET, reason,
    ))))

    private fun CompositeRunRecord.skip(component: CompositeComponent, reason: SkipReason) = ProbeResult.Skipped(
        ProbeContext(component.key, session.network?.id),
        session.startedAt.plusSeconds(1),
        reason,
        diagnosticSession = session,
    )

    private fun CompositeRun.report(history: List<CompositeRun> = emptyList()): CompositeReport =
        buildCompositeReport(this, history, record.session.startedAt.plusSeconds(5))

    private fun CompositeRun.row(history: List<CompositeRun> = emptyList()): CompositeReportComponent =
        report(history).controls.first { it.component.key == primary.key }

    private fun answer(ip: String) = DnsFact(
        DnsQuestion("fixture.test", 1),
        DiagnosticSource.DNS_WIRE,
        responseCode = 0,
        answers = listOf(DnsAnswerFact("fixture.test", 1, ip)),
    )

    private companion object {
        val start: Instant = Instant.parse("2026-11-30T12:00:00Z")
        val primary = CompositeComponent(ProbeKey(ProbeId("primary"), ProbeRevision(1)), "Primary", "main", true)
        val alternative = CompositeComponent(ProbeKey(ProbeId("alternate"), ProbeRevision(1)), "Alternative", "second", true)
        val owned = CompositeComponent(ProbeKey(ProbeId("owned"), ProbeRevision(1)), "My resource", "mine", false)
    }
}
