package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.Incident
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeExecutionGateway
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ResultRepository
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProbeExecutionCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val defaultProfileId = ProfileId("profile")
    private val networkA = network("wifi-a", Instant.parse("2026-11-01T10:00:00Z"))
    private val networkB = network("wifi-b", Instant.parse("2026-11-01T10:05:00Z"))
    private lateinit var provider: FakeNetworkProvider
    private lateinit var results: FakeResultRepository
    private lateinit var history: FakeHistoryRepository

    @Before
    fun setUp() {
        provider = FakeNetworkProvider(networkA)
        results = FakeResultRepository()
        history = FakeHistoryRepository()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun runSavesGatewayOutcomesWithExplicitMode() {
        val first = config("first")
        val second = config("second")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(first, second)), ProbeMode.BACKGROUND)

        runBlocking { awaitIdle(coordinator) }

        assertEquals(setOf(first.key, second.key), gateway.calls.map { it.first.key }.toSet())
        assertEquals(setOf(ProbeMode.BACKGROUND), gateway.calls.map { it.second }.toSet())
        assertEquals(2, results.saved.size)
        assertEquals(setOf<NetworkSnapshot?>(networkA), results.saved.map { it.second }.toSet())
        assertEquals(emptyMap<ProbeKey, String>(), coordinator.state.value.errors)
        assertEquals(0, provider.captures)
    }

    @Test
    fun compositeOwnerRejectsDuplicateAndCheckLevelCancelReleasesItsSlot() = runBlocking {
        val probe = config("composite")
        val entered = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val coordinator = coordinator(FakeGateway { _, _ -> error("Composite uses its captured session gateway") })
        val owner = async {
            coordinator.runCompositeStep(defaultProfileId, probe) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    closed.complete(Unit)
                }
            }
        }
        withTimeout(1_000) { entered.await() }
        assertNull(coordinator.runCompositeStep(defaultProfileId, probe) { error("Duplicate ran") })
        coordinator.cancel(probe.key)
        try {
            withTimeout(1_000) { owner.await() }
            error("Cancel did not reach the active composite check")
        } catch (_: CancellationException) {
            assertTrue(closed.isCompleted)
        }
        val result = completed(probe, networkA).result
        assertEquals(result, coordinator.runCompositeStep(defaultProfileId, probe) { result })
    }

    @Test
    fun stoppingOwnedBackgroundWorkDoesNotCancelAnIndependentManualRun() = runBlocking {
        val probe = config("scheduled")
        val manual = config("manual")
        val backgroundEntered = CompletableDeferred<Unit>()
        val manualEntered = CompletableDeferred<Unit>()
        val releaseManual = CompletableDeferred<Unit>()
        val backgroundClosed = CompletableDeferred<Unit>()
        val published = CopyOnWriteArrayList<ProbeKey>()
        val calls = CopyOnWriteArrayList<Pair<ProbeKey, ProbeMode>>()
        val coordinator = ProbeExecutionCoordinator(
            gateway = FakeGateway { _, _ -> error("Stored executions must use the shared production hook") },
            results = results,
            history = history,
            network = provider,
            scope = scope,
            probeEnabled = { _, _ -> true },
            executeStored = { _, config, mode, expectedSession ->
                calls += config.key to mode
                if (mode == ProbeMode.BACKGROUND) {
                    assertEquals("session", expectedSession)
                    backgroundEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        backgroundClosed.complete(Unit)
                    }
                }
                assertNull(expectedSession)
                manualEntered.complete(Unit)
                releaseManual.await()
                completed(config, networkA).result.also { published += config.key }
            },
        )

        withTimeout(5_000) {
            val session = async { coordinator.runBackground(defaultProfileId, probe, "session") }
            backgroundEntered.await()
            coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
            coordinator.retry(defaultProfileId, manual, ProbeMode.MANUAL)
            manualEntered.await()
            session.cancelAndJoin()
            backgroundClosed.await()
            coordinator.state.first { it.running == setOf(manual.key) }
            assertTrue(published.isEmpty())
            releaseManual.complete(Unit)
            awaitIdle(coordinator)
        }

        assertEquals(listOf(probe.key to ProbeMode.BACKGROUND, manual.key to ProbeMode.MANUAL), calls)
        assertEquals(listOf(manual.key), published)
    }

    @Test
    fun profileManualCancellationOnlyStopsItsOwnManualWork() = runBlocking {
        val background = config("background-owner")
        val manual = config("manual-owner")
        val queuedManual = config("manual-queued")
        val otherManual = config("another-profile")
        val selected = profile(listOf(background, manual, queuedManual, otherManual), maxConcurrentProbes = 1)
        val otherProfile = ProfileId("other")
        val started = Channel<Pair<ProbeKey, ProbeMode>>(Channel.UNLIMITED)
        val closed = Channel<ProbeKey>(Channel.UNLIMITED)
        val published = CopyOnWriteArrayList<ProbeKey>()
        val finish = CompletableDeferred<Unit>()
        val coordinator = ProbeExecutionCoordinator(
            gateway = FakeGateway { _, _ -> error("Stored executions must use the shared production hook") },
            results = results,
            history = history,
            network = provider,
            scope = scope,
            probeEnabled = { _, _ -> true },
            executeStored = { _, probe, mode, _ ->
                started.send(probe.key to mode)
                try {
                    finish.await()
                    currentCoroutineContext().ensureActive()
                    completed(probe, networkA).result.also { published += probe.key }
                } finally {
                    closed.trySend(probe.key)
                }
            },
        )
        val scheduled = async { coordinator.runBackground(selected.id, background, "session") }
        try {
            withTimeout(5_000) {
                assertEquals(background.key to ProbeMode.BACKGROUND, started.receive())
                coordinator.retry(otherProfile, otherManual, ProbeMode.MANUAL)
                assertEquals(otherManual.key to ProbeMode.MANUAL, started.receive())
                coordinator.run(selected, ProbeMode.MANUAL)
                assertEquals(manual.key to ProbeMode.MANUAL, started.receive())
                val active = coordinator.state.first { it.running.size == 4 }
                assertEquals(setOf(manual.key, queuedManual.key), active.manualRunningFor(selected.id))
                assertEquals(setOf(otherManual.key), active.manualRunningFor(otherProfile))
                assertTrue(started.tryReceive().isFailure)

                coordinator.cancelManual(selected.id)
                assertEquals(manual.key, closed.receive())
                val after = coordinator.state.first { it.running == setOf(background.key, otherManual.key) }
                assertTrue(after.manualRunningFor(selected.id).isEmpty())
                assertTrue(started.tryReceive().isFailure)
                assertTrue(published.isEmpty())

                finish.complete(Unit)
                scheduled.await()
                awaitIdle(coordinator)
                assertEquals(setOf(background.key, otherManual.key), published.toSet())
            }
        } finally {
            finish.complete(Unit)
        }
    }

    @Test
    fun runExcludesProbesDisabledInTheProfileSnapshot() {
        val enabled = config("enabled")
        val disabled = config("disabled")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)
        val profile = profile(listOf(enabled, disabled)).copy(disabledProbeIds = setOf(disabled.id))

        coordinator.run(profile, ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(listOf(enabled to ProbeMode.MANUAL), gateway.calls)
        assertEquals(listOf(enabled.key), results.saved.map { it.first.context.probe })
        assertTrue(coordinator.state.value.errors.isEmpty())
    }

    @Test
    fun disableWhileQueuedSkipsTheQueuedProbeAndKeepsTheAdmittedResult() {
        val probes = listOf(config("admitted"), config("queued"))
        val profile = profile(probes, maxConcurrentProbes = 1)
        val enabled = MutableStateFlow(true)
        val admitted = CompletableDeferred<ProbeConfig>()
        val releaseGateway = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            admitted.complete(config)
            releaseGateway.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway) { profileId, _ ->
            assertEquals(profile.id, profileId)
            enabled.value
        }

        coordinator.run(profile, ProbeMode.MANUAL)
        val admittedConfig = runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { state -> state.running == probes.map { it.key }.toSet() }
                admitted.await()
            }
        }
        enabled.value = false
        releaseGateway.complete(Unit)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(listOf(admittedConfig to ProbeMode.MANUAL), gateway.calls)
        val outcome = completed(admittedConfig, networkA)
        assertEquals(listOf(outcome.result to outcome.network), results.saved)
        assertTrue(coordinator.state.value.errors.isEmpty())
    }

    @Test
    fun gatewaySnapshotIsNotReplacedByProviderSnapshot() {
        val probe = config("probe")
        val laterSnapshot = networkA.copy(capturedAt = Instant.parse("2026-11-01T10:00:05Z"))
        val gateway = FakeGateway { config, _ -> completed(config, laterSnapshot) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals(laterSnapshot, results.saved.single().second)
        assertEquals(0, provider.captures)
    }

    @Test
    fun networklessSkipIsSaved() {
        val probe = config("unsupported")
        val gateway = FakeGateway { config, _ -> skipped(config) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, results.saved.size)
        assertNull(results.saved.single().second)
        assertTrue(coordinator.state.value.running.isEmpty())
        assertTrue(coordinator.state.value.errors.isEmpty())
    }

    @Test
    fun retrySavesGatewaySnapshot() {
        val probe = config("retry")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, gateway.calls.size)
        assertEquals(0, provider.captures)
        assertEquals(networkA, results.saved.single().second)
    }

    @Test
    fun retryUsesPersistedAvailabilityAndCanRunAgainAfterReenable() {
        val probe = config("toggle-retry")
        val removed = config("removed")
        val enabled = MutableStateFlow(true)
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway) { profileId, probeId ->
            assertEquals(defaultProfileId, profileId)
            if (probeId == probe.id) enabled.value else null
        }

        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }
        val initialResult = results.saved.single()

        enabled.value = false
        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
        coordinator.retry(defaultProfileId, removed, ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(listOf(probe to ProbeMode.MANUAL), gateway.calls)
        assertEquals(listOf(initialResult), results.saved)
        assertTrue(coordinator.state.value.errors.isEmpty())

        enabled.value = true
        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(List(2) { probe to ProbeMode.MANUAL }, gateway.calls)
        assertEquals(List(2) { probe.key }, results.saved.map { it.first.context.probe })
        assertEquals(initialResult, results.saved.first())
    }

    @Test
    fun testCallsGatewayManuallyButSavesNothingAndStaysOutOfRunningAndHistory() {
        val probe = config("editor")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        val outcome = runBlocking { coordinator.test(null, probe) }

        assertEquals(networkA, outcome?.network)
        assertEquals(listOf(ProbeMode.MANUAL), gateway.calls.map { it.second })
        assertEquals(0, provider.captures)
        assertTrue(results.saved.isEmpty())
        assertTrue(coordinator.state.value.running.isEmpty())
        assertTrue(coordinator.state.value.errors.isEmpty())
        assertTrue(history.stateCalls.isEmpty())
        assertTrue(history.recentCalls.isEmpty())
    }

    @Test
    fun editorTestBlocksSavedDisabledProbeButAllowsUnsavedDraft() = runBlocking {
        val disabled = config("saved-disabled")
        val draft = config("unsaved-draft")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway) { profileId, probeId ->
            assertEquals(defaultProfileId, profileId)
            assertEquals(disabled.id, probeId)
            false
        }

        assertNull(coordinator.test(defaultProfileId, disabled))
        assertTrue(gateway.calls.isEmpty())
        assertEquals(completed(draft, networkA), coordinator.test(null, draft))
        assertEquals(listOf(draft to ProbeMode.MANUAL), gateway.calls)
        assertTrue(results.saved.isEmpty())
    }

    @Test
    fun editorTestRechecksSavedEnablementAfterWaitingForAllFourSlots() = runBlocking {
        val saved = config("queued-editor")
        val occupied = List(4) { config("occupied-$it") }
        val releases = occupied.associate { it.key to CompletableDeferred<Unit>() }
        val entered = Channel<ProbeKey>(Channel.UNLIMITED)
        val waitingForSlot = CompletableDeferred<Unit>()
        val enabled = MutableStateFlow(true)
        val gateway = FakeGateway { config, _ ->
            releases[config.key]?.let { release ->
                entered.send(config.key)
                release.await()
            }
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway) { _, id -> id != saved.id || enabled.value }

        try {
            withTimeout(5_000) {
                occupied.forEach { coordinator.retry(defaultProfileId, it, ProbeMode.MANUAL) }
                repeat(4) { entered.receive() }
                val editor = async(EditorSuspension(waitingForSlot)) {
                    coordinator.test(defaultProfileId, saved)
                }
                waitingForSlot.await()
                enabled.value = false
                releases.getValue(occupied.first().key).complete(Unit)
                assertNull("A disabled saved check must not reach the editor gateway", editor.await())
                assertTrue(gateway.calls.none { it.first.key == saved.key })
            }
        } finally {
            releases.values.forEach { it.complete(Unit) }
            awaitIdle(coordinator)
        }
    }

    /** The IO segment returns to its dispatcher on suspension. All four permits are still held. */
    private class EditorSuspension(private val entered: CompletableDeferred<Unit>) :
        ThreadContextElement<Boolean>, AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<EditorSuspension>

        override fun updateThreadContext(context: CoroutineContext): Boolean =
            context[ContinuationInterceptor] === Dispatchers.IO

        override fun restoreThreadContext(context: CoroutineContext, oldState: Boolean) {
            if (oldState) entered.complete(Unit)
        }
    }

    @Test
    fun cancelSavesNothingAndDoesNotRecordAnError() {
        val probe = config("cancelled")
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        assertEquals(setOf(probe.key), coordinator.state.value.running)

        coordinator.cancel(probe.key)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(1, gateway.calls.size)
        assertTrue(results.saved.isEmpty())
        assertTrue(coordinator.state.value.errors.isEmpty())
    }

    @Test
    fun secondRunForSameProfileStartsOnlyOnce() {
        val probe = config("duplicate")
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        assertEquals(1, gateway.calls.size)
        assertEquals(setOf(probe.key), coordinator.state.value.running)
        assertEquals(
            "Another manual run is in progress",
            coordinator.state.value.errors[probe.key],
        )

        gate.complete(Unit)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, results.saved.size)
    }

    @Test
    fun queuedProbesSaveTheSnapshotReturnedForEachExecution() {
        val first = config("queued-first")
        val second = config("queued-second")
        val calls = AtomicInteger()
        val gateway = FakeGateway { config, _ ->
            val snapshot = if (calls.incrementAndGet() == 1) networkA else networkB
            completed(config, snapshot)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(
            profile(listOf(first, second), maxConcurrentProbes = 1),
            ProbeMode.MANUAL,
        )
        runBlocking { awaitIdle(coordinator) }

        assertEquals(setOf<NetworkSnapshot?>(networkA, networkB), results.saved.map { it.second }.toSet())
        assertEquals(2, results.saved.size)
    }

    @Test
    fun secondRunWhileProbesRunRecordsBusyError() {
        val probe = config("busy")
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking {
            withTimeout(5_000) {
                while (gateway.calls.isEmpty()) delay(1)
            }
        }
        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        assertEquals(
            "Another manual run is in progress",
            coordinator.state.value.errors[probe.key],
        )
        gate.complete(Unit)
        runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it.running.isEmpty() && it.errors.isEmpty() }
            }
        }
        assertEquals(1, results.saved.size)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(2, results.saved.size)
    }

    @Test
    fun retryWhileSameKeyRunsRecordsBusyAndClearsItWhenRunFinishes() {
        val probe = config("retry-busy")
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking {
            withTimeout(5_000) {
                while (gateway.calls.isEmpty()) delay(1)
            }
        }
        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
        assertEquals(
            "Another manual run is in progress",
            coordinator.state.value.errors[probe.key],
        )

        gate.complete(Unit)
        runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it.running.isEmpty() && it.errors.isEmpty() }
            }
        }
        assertEquals(1, results.saved.size)
    }

    @Test
    fun runJoinsExistingRetryForSameKeyAndReleasesProfileGate() {
        val probe = config("join-retry")
        val gatewayGate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gatewayGate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.retry(defaultProfileId, probe, ProbeMode.MANUAL)
        runBlocking {
            withTimeout(5_000) {
                while (gateway.calls.isEmpty()) delay(1)
            }
        }
        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        gatewayGate.complete(Unit)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, gateway.calls.size)
        assertEquals(1, results.saved.size)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(2, results.saved.size)
    }

    @Test
    fun differentProfilesCanRunConcurrently() {
        val first = config("shared-a")
        val second = config("shared-b")
        val gatewayGate = CompletableDeferred<Unit>()
        val gateway = FakeGateway { config, _ ->
            gatewayGate.await()
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(first), id = "profile-a"), ProbeMode.MANUAL)
        coordinator.run(profile(listOf(second), id = "profile-b"), ProbeMode.MANUAL)
        runBlocking {
            withTimeout(5_000) {
                while (gateway.calls.size < 2) delay(1)
            }
        }
        assertEquals(2, gateway.calls.size)
        gatewayGate.complete(Unit)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(2, results.saved.size)
    }

    @Test
    fun cancelAfterGatewayReturnsDoesNotSave() {
        val probe = config("cancel-before-save")
        lateinit var coordinator: ProbeExecutionCoordinator
        val gateway = FakeGateway(
            onExecute = { config, _ -> completed(config, networkA) },
            beforeReturn = { config -> coordinator.cancel(config.key) },
        )
        coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(0, results.saveCalls.get())
        assertTrue(results.saved.isEmpty())
    }

    @Test
    fun runHonorsProfileConcurrencyLimit() {
        val probes = (1..5).map { config("probe-$it") }
        val gate = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        val maximumActive = AtomicInteger()
        val gateway = FakeGateway { config, _ ->
            val nowActive = active.incrementAndGet()
            maximumActive.updateAndGet { maxOf(it, nowActive) }
            try {
                gate.await()
            } finally {
                active.decrementAndGet()
            }
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(probes, maxConcurrentProbes = 2), ProbeMode.MANUAL)

        assertEquals(2, gateway.calls.size)
        assertEquals(2, maximumActive.get())

        gate.complete(Unit)
        runBlocking { awaitIdle(coordinator) }

        assertEquals(5, results.saved.size)
        assertEquals(2, maximumActive.get())
    }

    @Test
    fun gatewayFailureSetsAnExplicitErrorWithoutSavingOrSynthesizingDown() {
        val failing = config("failing")
        val healthy = config("healthy")
        val gateway = FakeGateway { config, _ ->
            if (config.id == failing.id) throw IllegalStateException("gateway boom")
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(failing, healthy), maxConcurrentProbes = 2), ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals("gateway boom", coordinator.state.value.errors[failing.key])
        assertNull(coordinator.state.value.errors[healthy.key])
        assertEquals(listOf(healthy.key), results.saved.map { it.first.context.probe })
    }

    @Test
    fun saveFailureSetsAnExplicitErrorAndKeepsNoResult() {
        val probe = config("save-failure")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        results.failure = IllegalStateException("disk full")
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals("disk full", coordinator.state.value.errors[probe.key])
        assertTrue(results.saved.isEmpty())
        assertTrue(coordinator.state.value.running.isEmpty())
    }

    @Test
    fun connectivityChangeDuringRunKeepsTheResultOnTheOldNetwork() {
        val probe = config("network-change")
        val gateway = FakeGateway { config, _ ->
            provider.current.value = networkB
            completed(config, networkA)
        }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        runBlocking {
            awaitIdle(coordinator)
            withTimeout(5_000) {
                coordinator.state.first { it.currentNetwork?.id == networkB.id }
            }
        }
        assertEquals(networkA, results.saved.single().second)
        assertTrue(results.saved.none { it.second?.id == networkB.id })
    }

    @Test
    fun historyReadsFollowCurrentNetworkAndIncludeNetworklessEntries() = runBlocking {
        val probe = config("history")
        val coordinator = coordinator(FakeGateway { config, _ -> completed(config, networkA) })
        val keys = setOf(probe.key)

        assertEquals(emptyMap<ProbeKey, ProbeHistoryState>(), coordinator.observeState(keys).first())
        provider.current.value = networkB
        assertEquals(emptyMap<ProbeKey, ProbeHistoryState>(), coordinator.observeState(keys).first())
        provider.current.value = networkA
        assertEquals(emptyList<ProbeResult>(), coordinator.observeRecent(probe.key, limit = 7).first())
        provider.current.value = networkB
        assertEquals(emptyList<ProbeResult>(), coordinator.observeRecent(probe.key, limit = 7).first())

        assertEquals(
            listOf(
                FakeHistoryRepository.StateCall(keys, networkA.id, includeNetworkless = true),
                FakeHistoryRepository.StateCall(keys, networkB.id, includeNetworkless = true),
            ),
            history.stateCalls,
        )
        assertEquals(
            listOf(
                FakeHistoryRepository.RecentCall(probe.key, networkA.id, includeNetworkless = true, limit = 7),
                FakeHistoryRepository.RecentCall(probe.key, networkB.id, includeNetworkless = true, limit = 7),
            ),
            history.recentCalls,
        )
    }

    private fun coordinator(
        gateway: ProbeExecutionGateway,
        probeEnabled: suspend (ProfileId, ProbeId) -> Boolean? = { _, _ -> true },
    ): ProbeExecutionCoordinator =
        ProbeExecutionCoordinator(gateway, results, history, provider, scope, probeEnabled)

    private suspend fun awaitIdle(coordinator: ProbeExecutionCoordinator) {
        withTimeout(5_000) {
            coordinator.state.first { it.running.isEmpty() }
        }
    }

    private fun network(id: String, capturedAt: Instant) = NetworkSnapshot(
        id = NetworkId(id),
        capturedAt = capturedAt,
        transports = setOf(NetworkTransport.WIFI),
        ipFamilies = setOf(IpFamily.IPV4),
        validation = NetworkValidation.VALIDATED,
    )

    private fun config(id: String) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.TcpConnect(SocketEndpoint("example.com", 443)),
        timeout = 5.seconds,
    )

    private fun profile(
        probes: List<ProbeConfig>,
        maxConcurrentProbes: Int = 2,
        id: String = defaultProfileId.value,
    ) = MonitoringProfile(
        id = ProfileId(id),
        name = "Profile",
        preset = Preset("preset", "Preset", probes),
        groups = emptyList(),
        schedule = MonitoringSchedule(1.minutes, maxConcurrentProbes),
        thresholds = AlertThresholds(consecutiveFailures = 1, consecutiveSuccesses = 1),
        notifications = NotificationSettings(enabled = false),
    )

    private fun completed(config: ProbeConfig, snapshot: NetworkSnapshot) = ProbeExecutionOutcome(
        result = ProbeResult.Completed(
            context = ProbeContext(config.key, snapshot.id),
            recordedAt = Instant.parse("2026-11-01T10:00:01Z"),
            timing = ProbeTiming(1.seconds),
            outcome = ProbeOutcome.Matched,
        ),
        network = snapshot,
    )

    private fun skipped(config: ProbeConfig) = ProbeExecutionOutcome(
        result = ProbeResult.Skipped(
            context = ProbeContext(config.key, null),
            recordedAt = Instant.parse("2026-11-01T10:00:01Z"),
            reason = SkipReason.UNSUPPORTED,
        ),
        network = null,
    )

    private class FakeNetworkProvider(initial: NetworkSnapshot?) : NetworkSnapshotProvider {
        override val current = MutableStateFlow(initial)
        var captures = 0
        var captureFailure: Throwable? = null
        var captureGate: CompletableDeferred<Unit>? = null

        override suspend fun capture(): NetworkSnapshot? {
            captures++
            captureGate?.await()
            captureFailure?.let { throw it }
            return current.value
        }
    }

    private class FakeGateway(
        private val beforeReturn: (suspend (ProbeConfig) -> Unit)? = null,
        private val onExecute: suspend (ProbeConfig, ProbeMode) -> ProbeExecutionOutcome,
    ) : ProbeExecutionGateway {
        val calls = CopyOnWriteArrayList<Pair<ProbeConfig, ProbeMode>>()

        override suspend fun execute(config: ProbeConfig, mode: ProbeMode): ProbeExecutionOutcome {
            calls += config to mode
            beforeReturn?.invoke(config)
            return onExecute(config, mode)
        }
    }

    private class FakeResultRepository : ResultRepository {
        val saved = CopyOnWriteArrayList<Pair<ProbeResult, NetworkSnapshot?>>()
        val saveCalls = AtomicInteger()
        var failure: Throwable? = null
        var saveGate: CompletableDeferred<Unit>? = null

        override fun observeResults(context: ProbeContext): Flow<List<ProbeResult>> = flowOf(emptyList())

        override fun observeIncidents(profileId: ProfileId, networkId: NetworkId): Flow<List<Incident>> =
            flowOf(emptyList())

        override suspend fun saveResult(result: ProbeResult, network: NetworkSnapshot?) {
            saveCalls.incrementAndGet()
            saveGate?.await()
            failure?.let { throw it }
            saved += result to network
        }

        override suspend fun saveIncident(incident: Incident, network: NetworkSnapshot) = Unit
    }

    private class FakeHistoryRepository : ProbeHistoryRepository {
        data class StateCall(val keys: Set<ProbeKey>, val networkId: NetworkId?, val includeNetworkless: Boolean)
        data class RecentCall(
            val key: ProbeKey,
            val networkId: NetworkId?,
            val includeNetworkless: Boolean,
            val limit: Int,
        )

        val stateCalls = CopyOnWriteArrayList<StateCall>()
        val recentCalls = CopyOnWriteArrayList<RecentCall>()

        override fun observeState(
            keys: Set<ProbeKey>,
            networkId: NetworkId?,
            includeNetworkless: Boolean,
        ): Flow<Map<ProbeKey, ProbeHistoryState>> {
            stateCalls += StateCall(keys, networkId, includeNetworkless)
            return flowOf(emptyMap())
        }

        override fun observeRecent(
            key: ProbeKey,
            networkId: NetworkId?,
            includeNetworkless: Boolean,
            limit: Int,
        ): Flow<List<ProbeResult>> {
            recentCalls += RecentCall(key, networkId, includeNetworkless, limit)
            return flowOf(emptyList())
        }
    }
}
