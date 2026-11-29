package io.github.chuck852.linksonda.monitoring

import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitoringSchedulerTest {
    private val profileId = ProfileId("test-profile")
    private val wifi = MonitoringNetwork(sessionId = "wifi-session")
    private val cellular = MonitoringNetwork(sessionId = "cellular-session")
    private val defaultProbe = probe("only")
    private val wallTime = Instant.parse("2026-11-29T18:00:00Z")

    @Test
    fun noEligibleTargetsStopsWithoutCallingGateway() = runBlocking {
        val saved = profile(listOf(defaultProbe, probe("disabled"))).copy(
            disabledProbeIds = setOf(ProbeId("disabled")),
        )
        val clock = Clock()
        val scheduler = scheduler(clock, load = { saved }, approved = { it.id != defaultProbe.id })
        assertFalse(scheduler.hasEligible(profileId))
        scheduler.run(profileId, MutableStateFlow(false), MutableStateFlow(wifi)) { }
        assertTrue(clock.waits.tryReceive().isFailure)
    }

    @Test
    fun deepSleepRebasesNextTickAndRunsOneCurrentCycle() = runBlocking {
        val clock = Clock()
        val calls = Channel<Long>(Channel.UNLIMITED)
        val progress = MutableStateFlow(MonitoringProgress())
        val scheduler = scheduler(clock, load = { profile() }) { _, _, _ ->
            calls.send(clock.now.value)
            null
        }
        val session = launch {
            scheduler.run(profileId, MutableStateFlow(false), MutableStateFlow(wifi)) { progress.value = it }
        }
        try {
            assertEquals(0L, calls.next())
            assertEquals(60_000L, clock.waits.next())

            // The monotonic clock includes time suspended. Wall time is not read by the scheduler.
            clock.now.value = 365_000
            assertEquals(365_000L, calls.next())
            assertEquals(425_000L, clock.waits.next())
            assertEquals(5L, withTimeout(2_000) { progress.first { it.skippedIntervals != 0L } }.skippedIntervals)
            assertTrue(calls.tryReceive().isFailure)
        } finally {
            session.cancelAndJoin()
        }
    }

    @Test
    fun pauseCancelsOwnedCallAndResumeRunsOneCurrentCycle() = runBlocking {
        val clock = Clock()
        val paused = MutableStateFlow(false)
        val calls = Channel<Long>(Channel.UNLIMITED)
        val stopped = Channel<Unit>(Channel.UNLIMITED)
        val scheduler = scheduler(clock, load = { profile() }) { _, _, _ ->
            calls.send(clock.now.value)
            try {
                awaitCancellation()
            } finally {
                stopped.trySend(Unit)
            }
        }
        val session = launch { scheduler.run(profileId, paused, MutableStateFlow(wifi)) { } }
        try {
            assertEquals(0L, calls.next())
            paused.value = true
            stopped.next()
            clock.now.value = 1_000_000L
            assertTrue(calls.tryReceive().isFailure)
            paused.value = false
            assertEquals(1_000_000L, calls.next())
            assertTrue(calls.tryReceive().isFailure)
        } finally {
            session.cancelAndJoin()
        }
        stopped.next()
    }

    @Test
    fun networkHandoffLetsAdmittedCallFinishAndSkipsOldQueuedSlot() = runBlocking {
        val clock = Clock()
        val network = MutableStateFlow(wifi)
        val calls = Channel<Pair<ProbeId, String>>(Channel.UNLIMITED)
        val oldRun = CompletableDeferred<Unit>()
        val completedOldRun = CompletableDeferred<Unit>()
        val first = probe("first")
        val second = probe("second")
        val scheduler = scheduler(clock, load = { profile(listOf(first, second)) }) { _, config, expectedSession ->
            calls.send(config.id to expectedSession)
            if (expectedSession == wifi.sessionId) {
                oldRun.await()
                completedOldRun.complete(Unit)
            }
            null
        }
        val session = launch { scheduler.run(profileId, MutableStateFlow(false), network) { } }
        try {
            assertEquals(first.id to wifi.sessionId, calls.next())
            assertEquals(250L, clock.waits.next())
            network.value = cellular
            oldRun.complete(Unit)
            withTimeout(2_000) { completedOldRun.await() }
            clock.now.value = 250
            assertEquals(1_250L, clock.waits.next())
            assertTrue(calls.tryReceive().isFailure)

            clock.now.value = 1_250
            assertEquals(first.id to cellular.sessionId, calls.next())
        } finally {
            session.cancelAndJoin()
        }
    }

    @Test
    fun checksEditedOrDisabledDuringQueueNeverRunAsOldConfig() = runBlocking {
        val clock = Clock()
        val first = probe("first")
        val disabled = probe("disabled")
        val edited = probe("edited")
        var saved = profile(listOf(first, disabled, edited))
        val firstRun = CompletableDeferred<Unit>()
        val calls = Channel<ProbeConfig>(Channel.UNLIMITED)
        val scheduler = scheduler(clock, load = { saved }) { _, config, _ ->
            calls.send(config)
            if (config.id == first.id) firstRun.await()
            null
        }
        val session = launch { scheduler.run(profileId, MutableStateFlow(false), MutableStateFlow(wifi)) { } }
        try {
            assertEquals(first, calls.next())
            assertEquals(250L, clock.waits.next())
            saved = saved.copy(
                preset = saved.preset.copy(probes = listOf(first, disabled, edited.update(timeout = 7.seconds))),
                disabledProbeIds = setOf(disabled.id),
            )
            firstRun.complete(Unit)
            clock.now.value = 250
            assertEquals(500L, clock.waits.next())
            clock.now.value = 500
            assertEquals(60_000L, clock.waits.next())
            assertTrue(calls.tryReceive().isFailure)
        } finally {
            session.cancelAndJoin()
        }
    }

    @Test
    fun initialJitterSpacingAndImportedConcurrencyStayBounded() = runBlocking {
        val clock = Clock()
        val probes = List(5) { index -> probe("target-$index") }
        val completed = Channel<Unit>()
        val calls = Channel<Long>(Channel.UNLIMITED)
        val scheduler = scheduler(clock, load = { profile(probes, concurrent = 9) }, jitter = { it }) { _, _, _ ->
            calls.send(clock.now.value)
            completed.receive()
            null
        }
        val session = launch { scheduler.run(profileId, MutableStateFlow(false), MutableStateFlow(wifi)) { } }
        try {
            assertEquals(1_000L, clock.waits.next())
            assertTrue(calls.tryReceive().isFailure)
            clock.now.value = 1_000
            assertEquals(1_000L, calls.next())

            for (deadline in listOf(1_375L, 1_750L, 2_125L)) {
                assertEquals(deadline, clock.waits.next())
                clock.now.value = deadline
                assertEquals(deadline, calls.next())
            }
            assertEquals(2_500L, clock.waits.next())
            clock.now.value = 2_500
            assertTrue(calls.tryReceive().isFailure)
            completed.send(Unit)
            assertEquals(2_500L, calls.next())
        } finally {
            session.cancelAndJoin()
        }
    }

    @Test
    fun unknownAndOfflineRemainDistinctAndPolicySkipKeepsAllowedTime() = runBlocking {
        val clock = Clock()
        val network = MutableStateFlow(MonitoringNetwork())
        val progress = MutableStateFlow(MonitoringProgress())
        val nextAllowedAt = wallTime.plusSeconds(300)
        val calls = Channel<Unit>(Channel.UNLIMITED)
        val scheduler = scheduler(clock, load = { profile() }) { _, config, _ ->
            calls.send(Unit)
            ProbeResult.Skipped(
                ProbeContext(config.key, NetworkId("wifi")),
                wallTime,
                SkipReason.COOLDOWN,
                nextAllowedAt,
            )
        }
        val session = launch { scheduler.run(profileId, MutableStateFlow(false), network) { progress.value = it } }
        try {
            assertEquals(60_000L, clock.waits.next())
            assertTrue(calls.tryReceive().isFailure)
            assertEquals(null, progress.value.lastSkip)
            network.value = MonitoringNetwork(knownOffline = true)
            withTimeout(2_000) { progress.first { it.network.knownOffline && it.skippedIntervals >= 2 } }
            assertTrue(calls.tryReceive().isFailure)
            network.value = wifi
            clock.waits.nextMatching { it == 1_000L }
            clock.now.value = 1_000
            calls.next()
            val state = withTimeout(2_000) { progress.first { it.lastSkip == SkipReason.COOLDOWN } }
            assertEquals(nextAllowedAt, state.nextAllowedAt)
            assertEquals(wifi, state.network)
            network.value = MonitoringNetwork(knownOffline = true)
            val offline = withTimeout(2_000) { progress.first { it.network.knownOffline } }
            assertEquals(SkipReason.COOLDOWN, offline.lastSkip)
            assertEquals(nextAllowedAt, offline.nextAllowedAt)
        } finally {
            session.cancelAndJoin()
        }
    }

    @Test
    fun aServerRetryHintIsNotPresentedAsTheEffectiveAdmissionDeadline() = runBlocking {
        val clock = Clock()
        val progress = MutableStateFlow(MonitoringProgress())
        val scheduler = scheduler(clock, load = { profile() }) { _, config, _ ->
            ProbeResult.Completed(
                ProbeContext(config.key, NetworkId("wifi")),
                wallTime,
                ProbeTiming(1.seconds),
                ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED, wallTime.plusSeconds(30)),
            )
        }
        val session = launch {
            scheduler.run(profileId, MutableStateFlow(false), MutableStateFlow(wifi)) { progress.value = it }
        }
        try {
            val restricted = withTimeout(2_000) { progress.first { it.lastRestricted == RestrictionReason.RATE_LIMITED } }
            assertNull(restricted.nextAllowedAt)
        } finally {
            session.cancelAndJoin()
        }
    }

    private fun scheduler(
        clock: Clock,
        load: suspend (ProfileId) -> MonitoringProfile?,
        approved: (ProbeConfig) -> Boolean = { true },
        jitter: (Long) -> Long = { 0 },
        runProbe: suspend (ProfileId, ProbeConfig, String) -> ProbeResult? = { _, _, _ ->
            error("Unexpected gateway call")
        },
    ) = MonitoringScheduler(
        elapsedMillis = { clock.now.value },
        jitterMillis = jitter,
        loadProfile = load,
        isApproved = approved,
        runProbe = runProbe,
        wait = clock::wait,
    )

    private fun profile(
        probes: List<ProbeConfig> = listOf(defaultProbe),
        concurrent: Int = 1,
    ) = MonitoringProfile(
        id = profileId,
        name = "Profile",
        preset = Preset("preset", "Preset", probes),
        groups = emptyList(),
        schedule = MonitoringSchedule(60.seconds, concurrent),
        thresholds = AlertThresholds(3, 2),
        notifications = NotificationSettings(false),
    )

    private fun probe(id: String) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.TcpConnect(SocketEndpoint("127.0.0.1", 8080)),
        timeout = 5.seconds,
    )

    private class Clock {
        val now = MutableStateFlow(0L)
        val waits = Channel<Long>(Channel.UNLIMITED)

        suspend fun wait(millis: Long) {
            val deadline = now.value + millis
            waits.send(deadline)
            now.first { it >= deadline }
        }
    }

    private suspend fun <T> Channel<T>.next(): T = withTimeout(2_000) { receive() }

    private suspend fun <T> Channel<T>.nextMatching(predicate: (T) -> Boolean): T = withTimeout(2_000) {
        var value = receive()
        while (!predicate(value)) value = receive()
        value
    }
}
