package io.github.chuck852.linksonda.monitoring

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
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.execution.ProbeExecutionCoordinator
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitoringCancellationRegressionTest {
    @Test
    fun cancellingOnlyWorkerKeepsQueuedProbeAndNextCycleAlive() = runBlocking {
        verifyCancellationWithQueuedProbe(workers = 1)
    }

    @Test
    fun cancellingAllRunningProbesKeepsFullWorkerPoolReplaceable() = runBlocking {
        verifyCancellationWithQueuedProbe(workers = 2)
    }

    private suspend fun CoroutineScope.verifyCancellationWithQueuedProbe(workers: Int) {
        val blockerKeys = (1..workers).map { config("blocked-$it") }
        val queued = config("queued")
        val probes = blockerKeys + queued
        val profile = MonitoringProfile(
            id = ProfileId("monitoring-profile"),
            name = "Monitoring",
            preset = Preset("preset", "Preset", probes),
            groups = emptyList(),
            schedule = MonitoringSchedule(60.seconds, workers),
            thresholds = AlertThresholds(3, 2),
            notifications = NotificationSettings(false),
        )
        val clock = ControlledClock()
        val firstAttemptsToBlock = blockerKeys.mapTo(mutableSetOf()) { it.key }
        val started = Channel<ProbeKey>(Channel.UNLIMITED)
        val cancelled = Channel<ProbeKey>(Channel.UNLIMITED)
        val saved = Channel<ProbeResult.Completed>(Channel.UNLIMITED)
        val appJob = SupervisorJob()
        val coordinator = ProbeExecutionCoordinator(
            gateway = ProbeExecutionGateway { _, _ -> error("Background must use the stored execution path") },
            results = UnusedResultRepository,
            history = EmptyHistoryRepository,
            network = FixedNetworkProvider,
            scope = CoroutineScope(coroutineContext + appJob),
            probeEnabled = { _, _ -> true },
            executeStored = { profileId, probe, mode, sessionId ->
                assertEquals(profile.id, profileId)
                assertEquals(ProbeMode.BACKGROUND, mode)
                assertEquals(SESSION_ID, sessionId)
                started.trySend(probe.key)
                if (firstAttemptsToBlock.remove(probe.key)) {
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // Model a runner that observes cancellation but still offers a late outcome.
                        cancelled.trySend(probe.key)
                    }
                }
                val result = ProbeResult.Completed(
                    context = ProbeContext(probe.key, network.id),
                    recordedAt = network.capturedAt.plusMillis(clock.now.value),
                    timing = ProbeTiming(1.seconds),
                    outcome = ProbeOutcome.Matched,
                    networkAtRun = network,
                )
                currentCoroutineContext().ensureActive()
                saved.trySend(result)
                result
            },
        )
        val scheduler = MonitoringScheduler(
            elapsedMillis = { clock.now.value },
            jitterMillis = { 0 },
            loadProfile = { profile },
            isApproved = { true },
            runProbe = coordinator::runBackground,
            wait = clock::wait,
        )
        val session = launch {
            scheduler.run(profile.id, MutableStateFlow(false), MutableStateFlow(MonitoringNetwork(SESSION_ID))) { }
        }

        try {
            blockerKeys.forEachIndexed { index, blocked ->
                if (index > 0) clock.release(index * SLOT_SPACING)
                assertEquals(blocked.key, started.next("blocked probe $index enters the shared coordinator"))
            }
            // The producer resumes and suspends on the rendezvous queue while all workers are busy.
            clock.release(workers * SLOT_SPACING)
            val busy = requireWithin("all $workers workers become individually cancellable") {
                coordinator.state.first { it.running == blockerKeys.mapTo(mutableSetOf()) { probe -> probe.key } }
            }
            assertTrue(busy.errors.isEmpty())
            assertTrue("queued target must still be waiting", started.tryReceive().isFailure)

            for (blocked in blockerKeys) coordinator.cancel(blocked.key)
            assertEquals(
                blockerKeys.map { it.key }.toSet(),
                List(workers) { cancelled.next("running probe cancelled by key") }.toSet(),
            )
            assertEquals(queued.key, started.next("queued probe starts after all $workers workers were cancelled"))
            assertEquals(queued.key, saved.next("queued result survives without a cancelled result ahead of it").context.probe)
            assertTrue("cancelled calls must not publish late results", saved.tryReceive().isFailure)
            assertTrue("the monitoring session stays active", session.isActive)

            clock.release(CYCLE_LENGTH)
            probes.forEachIndexed { index, probe ->
                if (index > 0) clock.release(CYCLE_LENGTH + index * SLOT_SPACING)
                assertEquals(probe.key, started.next("probe $index in the next scheduled cycle"))
                assertEquals(probe.key, saved.next("result $index in the next scheduled cycle").context.probe)
            }
            val idle = requireWithin("the next cycle releases all coordinator jobs") {
                coordinator.state.first { it.running.isEmpty() }
            }
            assertTrue("explicit cancellation must not be reported as a failure", idle.errors.isEmpty())
        } finally {
            session.cancelAndJoin()
            appJob.cancelAndJoin()
        }
    }

    private class ControlledClock {
        val now = MutableStateFlow(0L)
        private val requested = Channel<Long>(Channel.UNLIMITED)
        private val released = Channel<Long>(Channel.UNLIMITED)

        suspend fun wait(milliseconds: Long) {
            val deadline = now.value + milliseconds
            requested.trySend(deadline)
            now.first { it >= deadline }
            released.trySend(deadline)
        }

        suspend fun release(deadline: Long) {
            assertEquals(deadline, requested.next("scheduler timer for $deadline ms"))
            now.value = deadline
            assertEquals(deadline, released.next("scheduler resumes at $deadline ms"))
        }
    }

    private object FixedNetworkProvider : NetworkSnapshotProvider {
        override val current = MutableStateFlow<NetworkSnapshot?>(network)
        override suspend fun capture() = current.value
    }

    private object UnusedResultRepository : ResultRepository {
        override fun observeResults(context: ProbeContext) = flowOf(emptyList<ProbeResult>())
        override fun observeIncidents(profileId: ProfileId, networkId: NetworkId) = flowOf(emptyList<Incident>())
        override suspend fun saveResult(result: ProbeResult, network: NetworkSnapshot?) =
            error("Stored runner owns persistence")
        override suspend fun saveIncident(incident: Incident, network: NetworkSnapshot) =
            error("Monitoring does not create incidents")
    }

    private object EmptyHistoryRepository : ProbeHistoryRepository {
        override fun observeState(keys: Set<ProbeKey>, networkId: NetworkId?, includeNetworkless: Boolean) =
            flowOf(emptyMap<ProbeKey, ProbeHistoryState>())

        override fun observeRecent(key: ProbeKey, networkId: NetworkId?, includeNetworkless: Boolean, limit: Int) =
            flowOf(emptyList<ProbeResult>())
    }

    private companion object {
        const val SESSION_ID = "wifi-session"
        const val SLOT_SPACING = 250L
        const val CYCLE_LENGTH = 60_000L
        val network = NetworkSnapshot(
            id = NetworkId("wifi"),
            capturedAt = Instant.parse("2026-11-30T12:00:00Z"),
            transports = setOf(NetworkTransport.WIFI),
            ipFamilies = setOf(IpFamily.IPV4),
            validation = NetworkValidation.VALIDATED,
        )

        fun config(id: String) = ProbeConfig(
            id = ProbeId(id),
            name = id,
            request = ProbeRequest.TcpConnect(
                SocketEndpoint("127.0.0.1", 8080 + (id.substringAfterLast('-').toIntOrNull() ?: 3)),
            ),
            timeout = 5.seconds,
        )

        suspend fun <T> Channel<T>.next(expectation: String): T =
            requireWithin(expectation) { receive() }

        suspend fun <T> requireWithin(expectation: String, block: suspend () -> T): T =
            withTimeoutOrNull(1_000) { block() }
                ?: throw AssertionError("Timed out waiting for $expectation")
    }
}
