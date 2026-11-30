package io.github.chuck852.linksonda.ui.profiles

import io.github.chuck852.linksonda.domain.AggregateStatus
import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeGroup
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.ProbeStatusObservation
import io.github.chuck852.linksonda.domain.ProbeStatusReduction
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.domain.addOrReplaceProbe
import io.github.chuck852.linksonda.domain.reduceProbeStatus
import io.github.chuck852.linksonda.storage.ProfileStatusHistory
import io.github.chuck852.linksonda.ui.checks.ProbeProtocol
import io.github.chuck852.linksonda.ui.overview.ManualCheckState
import io.github.chuck852.linksonda.ui.overview.OverviewFreshness
import io.github.chuck852.linksonda.ui.overview.OverviewMonitoring
import io.github.chuck852.linksonda.ui.theme.LinkSondaPalettes
import java.net.URI
import java.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileOverviewTest {
    private val tcp = ProbeConfig(
        ProbeId("tcp"),
        "TCP",
        ProbeRequest.TcpConnect(SocketEndpoint("example.com", 443)),
        5.minutes,
    )
    private val dns = ProbeConfig(
        ProbeId("dns"),
        "DNS",
        ProbeRequest.IcmpEcho("example.com", 1, 1),
        5.minutes,
    )
    private val profile = MonitoringProfile(
        id = ProfileId("home"),
        name = "Home",
        preset = Preset("home:preset", "Custom", listOf(tcp, dns)),
        groups = listOf(ProbeGroup("Web", setOf(tcp.id))),
        schedule = MonitoringSchedule(5.minutes, 2),
        thresholds = AlertThresholds(3, 2),
        notifications = NotificationSettings(false),
        networkControlProbeIds = setOf(tcp.id, dns.id),
    )

    @Test
    fun revokingHttpsApprovalPreservesTheNetworkAggregateAndPalette() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val own = ProbeConfig(
            ProbeId("own-https"),
            "Own HTTPS",
            ProbeRequest.Http(URI("https://own.example.test/health"), HttpMethod.GET, HttpExpectation(200..299)),
            5.seconds,
        )
        val configured = profile.copy(
            preset = profile.preset.copy(probes = listOf(tcp, own)),
            networkControlProbeIds = setOf(tcp.id),
        )
        val checkpoint = checkpointOf(listOf(completed(tcp, ProbeOutcome.Matched, now)) + failureStreak(own, now))
        fun project(approved: Set<ProbeId>) = configured.toOverviewUiState(
            "Other checks", now = now, network = testNetwork(now), statusHistory = checkpoint,
            approvedHttpsProbeIds = approved,
        )

        val approved = project(setOf(own.id))
        val revoked = project(emptySet())
        val reapproved = project(setOf(own.id))
        assertEquals(approved, reapproved)
        assertTrue(requireNotNull(approved.probe(own.id)).isBackgroundHttpsApproved)
        assertFalse(requireNotNull(revoked.probe(own.id)).isBackgroundHttpsApproved)
        assertFalse(requireNotNull(approved.probe(own.id)).isNetworkControl)
        assertFalse(requireNotNull(revoked.probe(own.id)).isNetworkControl)
        assertEquals(ProbeStatus.DOWN, approved.probe(own.id)?.confirmedStatus)
        assertEquals(ProbeStatus.DOWN, revoked.probe(own.id)?.confirmedStatus)
        assertEquals(AggregateStatus.AVAILABLE, approved.aggregateStatus)
        assertEquals(approved.aggregateStatus, revoked.aggregateStatus)
        assertEquals(
            LinkSondaPalettes.adaptive(approved.aggregateStatus, dark = false).primary,
            LinkSondaPalettes.adaptive(revoked.aggregateStatus, dark = false).primary,
        )
    }

    @Test
    fun onlyExplicitControlsAffectTheNetworkWithUnapprovedTcpHttpAndHttpsResources() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val resources = listOf(
            ProbeConfig(ProbeId("own-tcp"), "Own TCP", ProbeRequest.TcpConnect(SocketEndpoint("own.example.test", 443)), 5.seconds),
            ProbeConfig(ProbeId("own-http"), "Own HTTP", ProbeRequest.Http(
                URI("http://own.example.test/health"), HttpMethod.GET, HttpExpectation(200..299),
            ), 5.seconds),
            ProbeConfig(ProbeId("own-https"), "Own HTTPS", ProbeRequest.Http(
                URI("https://own.example.test/health"), HttpMethod.GET, HttpExpectation(200..299),
            ), 5.seconds),
        )
        val configured = profile.copy(
            preset = profile.preset.copy(probes = listOf(tcp) + resources),
            networkControlProbeIds = setOf(tcp.id),
        )
        val checkpoint = checkpointOf(listOf(completed(tcp, ProbeOutcome.Matched, now)) +
            resources.flatMap { failureStreak(it, now) })
        fun project(source: MonitoringProfile, approved: Set<ProbeId> = emptySet()) = source.toOverviewUiState(
            "Other checks", now = now, network = testNetwork(now), statusHistory = checkpoint,
            approvedHttpsProbeIds = approved,
        )

        val separate = project(configured)
        assertEquals(setOf(tcp.id), separate.probes.filter { it.isNetworkControl }.map { it.id }.toSet())
        assertEquals(resources.map { it.id }.toSet(), separate.probes.filterNot { it.isNetworkControl }.map { it.id }.toSet())
        assertTrue(resources.all { separate.probe(it.id)?.confirmedStatus == ProbeStatus.DOWN })
        assertEquals(AggregateStatus.AVAILABLE, separate.aggregateStatus)
        assertEquals(AggregateStatus.UNKNOWN, project(configured.copy(networkControlProbeIds = emptySet())).aggregateStatus)

        for (resource in resources) {
            val promoted = configured.addOrReplaceProbe(resource, "Web", networkControl = true)
            val promotedState = project(promoted)
            assertEquals(setOf(tcp.id, resource.id), promotedState.probes.filter { it.isNetworkControl }.map { it.id }.toSet())
            assertEquals(AggregateStatus.PARTIAL, promotedState.aggregateStatus)
            val demoted = promoted.addOrReplaceProbe(resource, "Web", networkControl = false)
            assertEquals(AggregateStatus.AVAILABLE, project(demoted).aggregateStatus)
        }

        val https = resources.last()
        val httpsControl = configured.addOrReplaceProbe(https, "Web", networkControl = true)
        val approved = project(httpsControl, setOf(https.id))
        val revoked = project(httpsControl)
        assertEquals(AggregateStatus.PARTIAL, approved.aggregateStatus)
        assertEquals(approved.aggregateStatus, revoked.aggregateStatus)
        assertTrue(requireNotNull(approved.probe(https.id)).isNetworkControl)
        assertTrue(requireNotNull(revoked.probe(https.id)).isNetworkControl)
        assertEquals(
            LinkSondaPalettes.adaptive(approved.aggregateStatus, dark = false).primary,
            LinkSondaPalettes.adaptive(revoked.aggregateStatus, dark = false).primary,
        )
    }

    @Test
    fun mapsStoredProfileWithoutInventingResults() {
        val state = profile.toOverviewUiState("Other checks")

        assertEquals("home", state.activeProfile?.id)
        assertEquals(300L, state.activeProfile?.intervalSeconds)
        assertEquals(listOf("Web", UNGROUPED_GROUP_ID), state.groups.map { it.id })
        assertEquals("Other checks", state.groups.last().name)
        assertEquals(2, state.probes.size)
        assertTrue(state.probes.all { it.status == ProbeStatus.UNKNOWN })
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
        assertEquals(OverviewMonitoring.NOT_CONFIGURED, state.monitoring)
        assertEquals(ManualCheckState.IDLE, state.manualCheck)
        assertFalse(state.isDemo)
        assertEquals(tcp, state.probe(tcp.id)?.config)
        assertEquals("dns", state.probe(dns.id)?.id?.value)
    }

    @Test
    fun emptyProfileHasNoGroupsOrChecks() {
        val empty = MonitoringProfile(
            id = ProfileId("empty"),
            name = "Empty",
            preset = Preset("empty:preset", "Custom", emptyList()),
            groups = emptyList(),
            schedule = MonitoringSchedule(1.minutes, 1),
            thresholds = AlertThresholds(1, 1),
            notifications = NotificationSettings(false),
        ).toOverviewUiState("Other checks")

        assertNull(empty.groups.firstOrNull())
        assertNull(empty.probes.firstOrNull())
        assertEquals("Empty", empty.activeProfile?.name)
        assertEquals(ManualCheckState.NO_ENABLED_CHECKS, empty.manualCheck)
    }

    @Test
    fun mapsCompletedResultAndRunningLifecycle() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val completed = completed(tcp, ProbeOutcome.Matched, now.minusSeconds(10))

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            running = setOf(tcp.key),
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(listOf(completed)),
            manualRunning = setOf(tcp.key),
        )

        val item = requireNotNull(state.probe(tcp.id))
        assertEquals(ProbeStatus.UP, item.status)
        assertEquals(completed, item.lastCompleted)
        assertEquals(ProbeFreshness.FRESH, item.freshness)
        assertEquals(ProbeLifecycle.RUNNING, item.state.lifecycle)
        assertEquals(ManualCheckState.RUNNING, state.manualCheck)
        assertEquals(OverviewMonitoring.NOT_CONFIGURED, state.monitoring)
        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun backgroundProbeKeepsManualCardIdleWithSeparateRunningLifecycle() {
        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            running = setOf(tcp.key),
        )

        assertEquals(ManualCheckState.IDLE, state.manualCheck)
        assertEquals(ProbeLifecycle.RUNNING, state.probe(tcp.id)?.state?.lifecycle)
        assertEquals(ProbeLifecycle.IDLE, state.probe(dns.id)?.state?.lifecycle)
    }

    @Test
    fun mixedProbeRunsKeepManualActivityScopedToItsOwningProfile() {
        val running = setOf(tcp.key, dns.key)
        val otherProfile = profile.copy(id = ProfileId("work"), name = "Work")
        val owner = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            running = running,
            manualRunning = setOf(dns.key),
        )
        val observer = otherProfile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            running = running,
        )

        assertEquals(ManualCheckState.RUNNING, owner.manualCheck)
        assertEquals(ManualCheckState.IDLE, observer.manualCheck)
        assertEquals(ProbeLifecycle.RUNNING, owner.probe(tcp.id)?.state?.lifecycle)
        assertEquals(ProbeLifecycle.RUNNING, owner.probe(dns.id)?.state?.lifecycle)
    }

    @Test
    fun restrictedAndSkippedAreNeverDown() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val restricted = completed(
            tcp,
            ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED),
            now,
        )
        val skipped = ProbeResult.Skipped(
            context = ProbeContext(dns.key, null),
            recordedAt = now,
            reason = SkipReason.NO_NETWORK,
        )
        val history = mapOf(
            tcp.key to ProbeHistoryState(
                ProbeState(
                    context = restricted.context,
                    status = ProbeStatus.UNKNOWN,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.FRESH,
                    lastCompleted = restricted,
                ),
                networklessSkipped = null,
            ),
            dns.key to ProbeHistoryState(
                ProbeState(
                    context = skipped.context,
                    status = ProbeStatus.UNKNOWN,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.MISSING,
                    lastSkipped = skipped,
                ),
                networklessSkipped = skipped,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            running = emptySet(),
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(listOf(restricted)),
        )

        assertEquals(ProbeStatus.UNKNOWN, state.probe(tcp.id)?.status)
        assertEquals(restricted, state.probe(tcp.id)?.lastCompleted)
        assertEquals(ProbeFreshness.FRESH, state.probe(tcp.id)?.freshness)
        assertEquals(ProbeFreshness.MISSING, state.probe(tcp.id)?.evidenceFreshness)
        assertEquals(ProbeStatus.UNKNOWN, state.probe(dns.id)?.status)
        assertEquals(SkipReason.NO_NETWORK, state.probe(dns.id)?.lastSkipped?.reason)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun inconclusiveResultKeepsItsReasonWithoutContributingAvailability() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val result = completed(tcp, ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED), now)

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = historyOf(result),
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(listOf(result)),
        )

        assertEquals(result, state.probe(tcp.id)?.lastCompleted)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
        assertEquals(AggregateStatus.UNKNOWN, state.groups.first { it.id == "Web" }.status)
    }

    @Test
    fun failedResultsReachThresholdBeforeConfirmingDown() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val failures = failureStreak(tcp, now)

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(failures),
        )

        assertEquals(ProbeStatus.DOWN, state.probe(tcp.id)?.status)
        assertEquals(ProbeStatus.DOWN, state.probe(tcp.id)?.confirmedStatus)
        assertEquals(failures.last(), state.probe(tcp.id)?.lastCompleted)
        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun completedResultAndNetworklessSkipDoNotMixContexts() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val completed = completed(tcp, ProbeOutcome.Matched, now.minusSeconds(30))
        val skipped = ProbeResult.Skipped(
            context = ProbeContext(tcp.key, null),
            recordedAt = now.minusSeconds(10),
            reason = SkipReason.NO_NETWORK,
        )
        val history = mapOf(
            tcp.key to ProbeHistoryState(
                ProbeState(
                    context = completed.context,
                    status = ProbeStatus.UP,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.FRESH,
                    lastCompleted = completed,
                ),
                networklessSkipped = skipped,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            running = emptySet(),
            now = now,
            network = testNetwork(now),
        )

        val item = requireNotNull(state.probe(tcp.id))
        assertEquals(completed, item.lastCompleted)
        assertNull(item.lastSkipped)
    }

    @Test
    fun runningKeysFromAnotherProfileDoNotMarkThisProfileRunning() {
        val other = ProbeConfig(
            ProbeId("other"),
            "Other",
            ProbeRequest.TcpConnect(SocketEndpoint("other.example", 443)),
            5.minutes,
        )

        val state = profile.toOverviewUiState(
            "Other checks",
            running = setOf(other.key),
        )

        assertTrue(state.probes.all { it.state.lifecycle == ProbeLifecycle.IDLE })
        assertEquals(ManualCheckState.IDLE, state.manualCheck)
    }

    @Test
    fun networkSummaryUsesCurrentSnapshot() {
        val network = NetworkSnapshot(
            id = NetworkId("wifi"),
            capturedAt = Instant.parse("2026-11-29T12:00:00Z"),
            transports = setOf(NetworkTransport.WIFI),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )

        val state = profile.toOverviewUiState("Other checks", network = network)

        assertTrue(state.network.contextKnown)
        assertEquals(setOf(NetworkTransport.WIFI), state.network.transports)
        assertEquals(NetworkValidation.VALIDATED, state.network.validation)
    }

    @Test
    fun oldCompletedResultIsStale() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val completed = completed(tcp, ProbeOutcome.Matched, now.minusSeconds(601))
        val history = mapOf(
            tcp.key to ProbeHistoryState(
                ProbeState(
                    context = completed.context,
                    status = ProbeStatus.UNKNOWN,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.FRESH,
                    lastCompleted = completed,
                ),
                networklessSkipped = null,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            running = emptySet(),
            now = now,
            network = testNetwork(now),
        )

        assertEquals(ProbeFreshness.STALE, state.probe(tcp.id)?.freshness)
    }

    @Test
    fun mixedUpAndDownIsPartial() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val observations = listOf(completed(tcp, ProbeOutcome.Matched, now)) + failureStreak(dns, now)

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(OverviewFreshness.FRESH, state.freshness)
        assertEquals(AggregateStatus.AVAILABLE, state.groups.first { it.id == "Web" }.status)
        assertEquals(AggregateStatus.UNAVAILABLE, state.groups.first { it.id == UNGROUPED_GROUP_ID }.status)
        assertEquals(
            mapOf(ProbeProtocol.TCP to AggregateStatus.AVAILABLE, ProbeProtocol.ICMP to AggregateStatus.UNAVAILABLE),
            state.protocols.associate { it.protocol to it.status },
        )
    }

    @Test
    fun legacyRawResultIsVisibleWithoutRestoringConfirmation() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val failed = completed(tcp, ProbeOutcome.Failed(FailureReason.TIMEOUT), now)
        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = historyOf(failed),
            now = now,
            network = testNetwork(now),
        )

        val item = requireNotNull(state.probe(tcp.id))
        assertEquals(failed, item.lastCompleted)
        assertEquals(ProbeFreshness.FRESH, item.freshness)
        assertEquals(ProbeStatus.UNKNOWN, item.status)
        assertEquals(ProbeStatus.UNKNOWN, item.confirmedStatus)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun pendingFailureKeepsConfirmedAggregateAndExpiresAfterFreshnessWindow() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val failed = completed(tcp, ProbeOutcome.Failed(FailureReason.TIMEOUT), now)
        val checkpoint = checkpointOf(listOf(
            completed(tcp, ProbeOutcome.Matched, now.minusSeconds(10)),
            completed(dns, ProbeOutcome.Matched, now),
            failed,
        ))

        fun project(at: Instant) = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = at,
            network = testNetwork(now),
            statusHistory = checkpoint,
        )

        val pending = project(now)
        val item = requireNotNull(pending.probe(tcp.id))
        assertEquals(ProbeStatus.PENDING, item.status)
        assertEquals(ProbeStatus.UP, item.confirmedStatus)
        assertEquals(failed, item.lastCompleted)
        assertEquals(AggregateStatus.AVAILABLE, pending.aggregateStatus)
        assertEquals(pending, project(now))
        assertEquals(AggregateStatus.AVAILABLE, project(now.plusSeconds(600)).aggregateStatus)

        val expired = project(now.plusSeconds(601))
        assertEquals(AggregateStatus.UNKNOWN, expired.aggregateStatus)
        assertEquals(OverviewFreshness.STALE, expired.freshness)
        assertEquals(ProbeStatus.UNKNOWN, expired.probe(tcp.id)?.status)
        assertEquals(ProbeFreshness.STALE, expired.probe(tcp.id)?.evidenceFreshness)
        assertEquals(failed, expired.probe(tcp.id)?.lastCompleted)
    }

    @Test
    fun mixedGroupIsPartial() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val grouped = profile.copy(groups = listOf(ProbeGroup("All", setOf(tcp.id, dns.id))))
        val observations = listOf(completed(tcp, ProbeOutcome.Matched, now)) + failureStreak(dns, now)

        val state = grouped.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.PARTIAL, state.groups.single().status)
        assertEquals(2, state.groups.single().totalProbes)
    }

    @Test
    fun allDownFreshIsUnavailable() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(failureStreak(tcp, now) + failureStreak(dns, now)),
        )

        assertEquals(AggregateStatus.UNAVAILABLE, state.aggregateStatus)
        assertEquals(ProbeStatus.DOWN, state.probe(tcp.id)?.status)
        assertEquals(ProbeStatus.DOWN, state.probe(dns.id)?.status)
    }

    @Test
    fun allUpFreshIsAvailable() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val observations = listOf(
            completed(tcp, ProbeOutcome.Matched, now),
            completed(dns, ProbeOutcome.Matched, now),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.AVAILABLE, state.aggregateStatus)
        assertEquals(OverviewFreshness.FRESH, state.freshness)
        assertEquals(AggregateStatus.AVAILABLE, state.groups.first { it.id == "Web" }.status)
    }

    @Test
    fun disabledFailureKeepsHistoryAndDoesNotAffectEnabledSummary() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val matched = completed(tcp, ProbeOutcome.Matched, now.minusSeconds(20))
        val failed = completed(dns, ProbeOutcome.Failed(FailureReason.TIMEOUT), now)
        val state = profile.copy(
            groups = listOf(ProbeGroup("Both", setOf(tcp.id, dns.id))),
            disabledProbeIds = setOf(dns.id),
        ).toOverviewUiState(
            "Other checks", historyOf(matched, failed), now = now, network = testNetwork(now),
            statusHistory = checkpointOf(listOf(matched) + failureStreak(dns, now)),
        )

        assertEquals(AggregateStatus.AVAILABLE, state.aggregateStatus)
        assertEquals(OverviewFreshness.FRESH, state.freshness)
        assertEquals(20L, state.lastUpdatedSecondsAgo)
        assertEquals(1, state.groups.single().availableProbes)
        assertEquals(1, state.groups.single().enabledProbes)
        assertEquals(2, state.groups.single().totalProbes)
        val disabled = requireNotNull(state.probe(dns.id))
        assertFalse(disabled.isEnabled)
        assertEquals(failed, disabled.lastCompleted)
        assertEquals(ProbeStatus.UNKNOWN, disabled.confirmedStatus)
        assertEquals(listOf(ProbeProtocol.TCP), state.protocols.map { it.protocol })
    }

    @Test
    fun allDisabledKeepsGroupsAndInFlightLifecycleWithoutNewRun() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val disabled = profile.copy(disabledProbeIds = setOf(tcp.id, dns.id))
        val history = historyOf(completed(tcp, ProbeOutcome.Matched, now))
        val idle = disabled.toOverviewUiState("Other checks", history, now = now, network = testNetwork(now))
        val inFlight = disabled.toOverviewUiState(
            "Other checks", history, running = setOf(tcp.key), now = now, network = testNetwork(now),
            manualRunning = setOf(tcp.key),
        )

        assertEquals(AggregateStatus.UNKNOWN, idle.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, idle.freshness)
        assertNull(idle.lastUpdatedSecondsAgo)
        assertEquals(ManualCheckState.NO_ENABLED_CHECKS, idle.manualCheck)
        assertEquals(2, idle.groups.size)
        assertTrue(idle.groups.all { it.enabledProbes == 0 })
        assertEquals(2, idle.probes.count { !it.isEnabled })
        assertEquals(ManualCheckState.RUNNING, inFlight.manualCheck)
        assertEquals(ProbeLifecycle.RUNNING, inFlight.probe(tcp.id)?.state?.lifecycle)
    }

    @Test
    fun staleResultPreventsAvailableAggregate() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val observations = listOf(
            completed(tcp, ProbeOutcome.Matched, now),
            completed(dns, ProbeOutcome.Matched, now.minusSeconds(601)),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(OverviewFreshness.STALE, state.freshness)
        assertEquals(ProbeFreshness.STALE, state.probe(dns.id)?.freshness)
        assertEquals(AggregateStatus.UNKNOWN, state.groups.last().status)
        assertEquals(0, state.groups.last().availableProbes)
    }

    @Test
    fun missingResultPreventsAvailableAggregate() {
        val now = Instant.parse("2026-11-29T12:00:00Z")

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(listOf(completed(tcp, ProbeOutcome.Matched, now))),
        )

        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun allDownWithOneStaleIsPartialForProfileAndGroup() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val grouped = profile.copy(groups = listOf(ProbeGroup("All", setOf(tcp.id, dns.id))))
        val observations = failureStreak(tcp, now) + failureStreak(dns, now.minusSeconds(601))

        val state = grouped.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(AggregateStatus.PARTIAL, state.groups.single().status)
        assertEquals(OverviewFreshness.STALE, state.freshness)
        assertEquals(ProbeStatus.DOWN, state.probe(tcp.id)?.status)
        assertEquals(ProbeStatus.UNKNOWN, state.probe(dns.id)?.status)
        assertEquals(observations.last(), state.probe(dns.id)?.lastCompleted)
    }

    @Test
    fun allDownAcrossSeparateGroupsWithOneStaleIsPartial() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val observations = failureStreak(tcp, now) + failureStreak(dns, now.minusSeconds(601))

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = testNetwork(now),
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.PARTIAL, state.aggregateStatus)
        assertEquals(AggregateStatus.UNAVAILABLE, state.groups.first { it.id == "Web" }.status)
        assertEquals(AggregateStatus.UNKNOWN, state.groups.first { it.id == UNGROUPED_GROUP_ID }.status)
    }

    @Test
    fun historyForTheCurrentNetworkIsShownInProfileAndGroup() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val grouped = profile.copy(groups = listOf(ProbeGroup("All", setOf(tcp.id, dns.id))))
        val network = NetworkSnapshot(
            id = NetworkId("test-network"),
            capturedAt = now,
            transports = setOf(NetworkTransport.WIFI),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )
        val observations = listOf(
            completed(tcp, ProbeOutcome.Matched, now),
            completed(dns, ProbeOutcome.Matched, now),
        )

        val state = grouped.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            now = now,
            network = network,
            statusHistory = checkpointOf(observations),
        )

        assertEquals(AggregateStatus.AVAILABLE, state.aggregateStatus)
        assertEquals(AggregateStatus.AVAILABLE, state.groups.single().status)
        assertEquals(ProbeStatus.UP, state.probe(tcp.id)?.status)
        assertEquals(ProbeStatus.UP, state.probe(dns.id)?.status)
        assertEquals(OverviewFreshness.FRESH, state.freshness)
    }

    @Test
    fun networklessOnlySkipIsUnknownAndKeepsTheReason() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val network = NetworkSnapshot(
            id = NetworkId("test-network"),
            capturedAt = now,
            transports = setOf(NetworkTransport.WIFI),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )
        val skipped = ProbeResult.Skipped(
            context = ProbeContext(dns.key, null),
            recordedAt = now,
            reason = SkipReason.NO_NETWORK,
        )
        val history = mapOf(
            dns.key to ProbeHistoryState(
                current = ProbeState(
                    context = ProbeContext(dns.key, network.id),
                    status = ProbeStatus.UNKNOWN,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.MISSING,
                ),
                networklessSkipped = skipped,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            now = now,
            network = network,
        )

        val item = requireNotNull(state.probe(dns.id))
        assertEquals(ProbeStatus.UNKNOWN, item.status)
        assertEquals(SkipReason.NO_NETWORK, item.lastSkipped?.reason)
        assertEquals(ProbeFreshness.MISSING, item.freshness)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
    }

    @Test
    fun historyFromANetworkIsNotShownWhileTheCurrentNetworkIsUnknown() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val completed = completed(tcp, ProbeOutcome.Matched, now)
        val history = mapOf(
            tcp.key to ProbeHistoryState(
                current = ProbeState(
                    context = completed.context,
                    status = ProbeStatus.UP,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.FRESH,
                    lastCompleted = completed,
                ),
                networklessSkipped = null,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            now = now,
            network = null,
        )

        val item = requireNotNull(state.probe(tcp.id))
        assertEquals(ProbeStatus.UNKNOWN, item.status)
        assertNull(item.lastCompleted)
        assertEquals(ProbeFreshness.MISSING, item.freshness)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
    }

    @Test
    fun historyFromAnotherNetworkIsNotAttachedToTheCurrentNetwork() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val completed = completed(tcp, ProbeOutcome.Matched, now)
        val otherNetwork = NetworkSnapshot(
            id = NetworkId("other-network"),
            capturedAt = now,
            transports = setOf(NetworkTransport.CELLULAR),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )
        val history = mapOf(
            tcp.key to ProbeHistoryState(
                current = ProbeState(
                    context = completed.context,
                    status = ProbeStatus.UP,
                    lifecycle = ProbeLifecycle.IDLE,
                    freshness = ProbeFreshness.FRESH,
                    lastCompleted = completed,
                ),
                networklessSkipped = null,
            ),
        )

        val state = profile.toOverviewUiState(
            ungroupedGroupName = "Other checks",
            history = history,
            now = now,
            network = otherNetwork,
        )

        val item = requireNotNull(state.probe(tcp.id))
        assertEquals(ProbeStatus.UNKNOWN, item.status)
        assertNull(item.lastCompleted)
        assertEquals(ProbeFreshness.MISSING, item.freshness)
        assertEquals(OverviewFreshness.MISSING, state.freshness)
        assertEquals(AggregateStatus.UNKNOWN, state.aggregateStatus)
    }

    @Test
    fun confirmationFromAnotherProfileNetworkOrRevisionIsIgnored() {
        val now = Instant.parse("2026-11-29T12:00:00Z")
        val matched = completed(tcp, ProbeOutcome.Matched, now)
        val checkpoint = checkpointOf(listOf(matched))
        val network = testNetwork(now)
        val revised = tcp.update(timeout = 6.minutes)
        val scenarios = listOf(
            Triple(profile.copy(id = ProfileId("another")), network, checkpoint),
            Triple(profile, network.copy(id = NetworkId("cellular")), checkpoint),
            Triple(profile.copy(preset = profile.preset.copy(probes = listOf(revised, dns))), network, checkpoint),
        )

        for ((selectedProfile, currentNetwork, history) in scenarios) {
            val projected = selectedProfile.toOverviewUiState(
                ungroupedGroupName = "Other checks",
                now = now,
                network = currentNetwork,
                statusHistory = history,
            )

            assertEquals(AggregateStatus.UNKNOWN, projected.aggregateStatus)
            assertEquals(ProbeStatus.UNKNOWN, projected.probe(tcp.id)?.confirmedStatus)
            assertNull(projected.probe(tcp.id)?.lastCompleted)
        }
    }

    private fun testNetwork(now: Instant) = NetworkSnapshot(
        id = NetworkId("test-network"),
        capturedAt = now,
        transports = setOf(NetworkTransport.WIFI),
        ipFamilies = setOf(IpFamily.IPV4),
        validation = NetworkValidation.VALIDATED,
    )

    private fun historyOf(vararg results: ProbeResult) = results.associate { result ->
        val completed = result as? ProbeResult.Completed
        val skipped = result as? ProbeResult.Skipped
        result.context.probe to ProbeHistoryState(
            current = ProbeState(
                context = result.context,
                status = ProbeStatus.UNKNOWN,
                lifecycle = ProbeLifecycle.IDLE,
                freshness = if (completed == null) ProbeFreshness.MISSING else ProbeFreshness.FRESH,
                lastCompleted = completed,
                lastSkipped = skipped,
            ),
            networklessSkipped = skipped?.takeIf {
                it.context.networkId == null &&
                    it.reason in setOf(SkipReason.UNSUPPORTED, SkipReason.NO_NETWORK)
            },
        )
    }

    private fun checkpointOf(observations: List<ProbeResult.Completed>): ProfileStatusHistory {
        val reductions = observations.withIndex().groupBy { it.value.context.probe }.mapValues { (_, rows) ->
            var reduction: ProbeStatusReduction? = null
            for ((index, result) in rows) {
                reduction = reduceProbeStatus(
                    previous = reduction,
                    context = result.context,
                    thresholds = profile.thresholds,
                    now = result.recordedAt,
                    freshFor = profile.schedule.interval * 2,
                    observation = ProbeStatusObservation(index + 1L, result),
                )
            }
            requireNotNull(reduction)
        }
        return ProfileStatusHistory(profile.id, "test-session", NetworkId("test-network"), reductions)
    }

    private fun failureStreak(config: ProbeConfig, latestAt: Instant): List<ProbeResult.Completed> {
        val count = profile.thresholds.consecutiveFailures
        return List(count) { index ->
            completed(config, ProbeOutcome.Failed(FailureReason.TIMEOUT), latestAt.minusSeconds(count - index - 1L))
        }
    }

    private fun completed(
        config: ProbeConfig,
        outcome: ProbeOutcome,
        recordedAt: Instant,
    ): ProbeResult.Completed {
        val network = NetworkSnapshot(
            id = NetworkId("test-network"),
            capturedAt = recordedAt,
            transports = setOf(NetworkTransport.WIFI),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )
        return ProbeResult.Completed(
            context = ProbeContext(config.key, network.id),
            recordedAt = recordedAt,
            timing = ProbeTiming(1.seconds),
            outcome = outcome,
        )
    }
}
