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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    fun runSavesEveryOutcomeWithTheCapturedSnapshotAndExplicitMode() {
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
        assertEquals(1, provider.captures)
    }

    @Test
    fun runBindsOutcomesToTheSnapshotCapturedBeforeExecution() {
        val probe = config("probe")
        val laterSnapshot = networkA.copy(capturedAt = Instant.parse("2026-11-01T10:00:05Z"))
        val gateway = FakeGateway { config, _ -> completed(config, laterSnapshot) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals(networkA, results.saved.single().second)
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
    fun retryCapturesOneSnapshotAndSaves() {
        val probe = config("retry")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.retry(probe, ProbeMode.MANUAL)

        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, gateway.calls.size)
        assertEquals(1, provider.captures)
        assertEquals(networkA, results.saved.single().second)
    }

    @Test
    fun testCallsGatewayManuallyButSavesNothingAndStaysOutOfRunningAndHistory() {
        val probe = config("editor")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        val outcome = runBlocking { coordinator.test(probe) }

        assertEquals(networkA, outcome.network)
        assertEquals(listOf(ProbeMode.MANUAL), gateway.calls.map { it.second })
        assertEquals(1, provider.captures)
        assertTrue(results.saved.isEmpty())
        assertTrue(coordinator.state.value.running.isEmpty())
        assertTrue(coordinator.state.value.errors.isEmpty())
        assertTrue(history.stateCalls.isEmpty())
        assertTrue(history.recentCalls.isEmpty())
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
    fun secondRunBeforeCaptureFinishesIsRejected() {
        val probe = config("slow-capture")
        provider.captureGate = CompletableDeferred()
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)

        assertEquals(1, provider.captures)
        provider.captureGate?.complete(Unit)
        runBlocking { awaitIdle(coordinator) }
        assertEquals(1, gateway.calls.size)
        assertEquals(1, results.saved.size)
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
        coordinator.retry(probe, ProbeMode.MANUAL)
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

        coordinator.retry(probe, ProbeMode.MANUAL)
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
        val saveGate = CompletableDeferred<Unit>()
        results.saveGate = saveGate
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(probe)), ProbeMode.MANUAL)
        runBlocking {
            withTimeout(5_000) {
                while (results.saveCalls.get() == 0) delay(1)
            }
        }
        coordinator.cancel(probe.key)
        saveGate.complete(Unit)
        runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it.running.isEmpty() }
            }
        }
        assertTrue(results.saved.isEmpty())
    }

    @Test
    fun captureFailureRecordsAnErrorForEveryProfileKeyWithoutStartingThem() {
        val first = config("capture-failure-1")
        val second = config("capture-failure-2")
        provider.captureFailure = IllegalStateException("network provider boom")
        val gateway = FakeGateway { config, _ -> completed(config, networkA) }
        val coordinator = coordinator(gateway)

        coordinator.run(profile(listOf(first, second)), ProbeMode.MANUAL)

        runBlocking {
            withTimeout(5_000) {
                coordinator.state.first { it.errors.isNotEmpty() }
            }
        }
        assertEquals(
            setOf(first.key, second.key),
            coordinator.state.value.errors.keys,
        )
        assertEquals("network provider boom", coordinator.state.value.errors[first.key])
        assertTrue(coordinator.state.value.running.isEmpty())
        assertTrue(gateway.calls.isEmpty())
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

    private fun coordinator(gateway: ProbeExecutionGateway): ProbeExecutionCoordinator =
        ProbeExecutionCoordinator(gateway, results, history, provider, scope)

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
        id: String = "profile",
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
        private val onExecute: suspend (ProbeConfig, ProbeMode) -> ProbeExecutionOutcome,
    ) : ProbeExecutionGateway {
        val calls = CopyOnWriteArrayList<Pair<ProbeConfig, ProbeMode>>()

        override suspend fun execute(config: ProbeConfig, mode: ProbeMode): ProbeExecutionOutcome {
            calls += config to mode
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
