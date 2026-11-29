package io.github.chuck852.linksonda.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRevision
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomProbeHistoryRepositoryTest {
    private lateinit var database: LinkSondaDatabase
    private lateinit var results: RoomResultRepository
    private lateinit var history: RoomProbeHistoryRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, LinkSondaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        results = RoomResultRepository(database)
        history = RoomProbeHistoryRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun stateUsesExactKeyAndRevision() = runBlocking {
        val key = StorageFixtures.tcp.key
        val otherRevision = key.copy(revision = ProbeRevision(2))
        save(completed(key = key, recordedAt = at(1)))
        save(completed(key = otherRevision, recordedAt = at(2)))

        val states = history.observeState(
            keys = setOf(key, otherRevision),
            networkId = StorageFixtures.networkId,
            includeNetworkless = true,
        ).first()

        assertEquals(at(1), states.getValue(key).current.lastCompleted?.recordedAt)
        assertEquals(at(2), states.getValue(otherRevision).current.lastCompleted?.recordedAt)
    }

    @Test
    fun stateDoesNotMixNetworks() = runBlocking {
        val otherNetwork = NetworkId("wifi-2")
        save(completed(recordedAt = at(1)))
        save(
            completed(
                network = otherNetwork,
                outcome = ProbeOutcome.Failed(FailureReason.TIMEOUT),
                recordedAt = at(2),
            ),
        )

        val current = loadState()
        assertEquals(ProbeStatus.UP, current.current.status)
        assertEquals(at(1), current.current.lastCompleted?.recordedAt)

        val other = loadState(networkId = otherNetwork)
        assertEquals(ProbeStatus.DOWN, other.current.status)
        assertEquals(at(2), other.current.lastCompleted?.recordedAt)
    }

    @Test
    fun networklessSkipStaysOutOfCurrentState() = runBlocking {
        val key = StorageFixtures.tcp.key
        save(completed(recordedAt = at(1)))
        save(skipped(key = key, network = null, reason = SkipReason.UNSUPPORTED, recordedAt = at(2)))
        // A networkless skip that is not a pre-network reason is never surfaced as networklessSkipped.
        save(skipped(key = key, network = null, reason = SkipReason.BUDGET, recordedAt = at(3)))

        val withNetworkless = loadState(key)
        assertEquals(ProbeStatus.UP, withNetworkless.current.status)
        assertNull(withNetworkless.current.lastSkipped)
        assertEquals(SkipReason.UNSUPPORTED, withNetworkless.networklessSkipped?.reason)
        assertEquals(at(2), withNetworkless.networklessSkipped?.recordedAt)

        val withoutNetworkless = loadState(key, includeNetworkless = false)
        assertNull(withoutNetworkless.networklessSkipped)
    }

    @Test
    fun currentSkipKeepsOlderCompletedState() = runBlocking {
        save(completed(recordedAt = at(1)))
        save(skipped(reason = SkipReason.COOLDOWN, recordedAt = at(2)))

        val state = loadState()
        assertEquals(ProbeStatus.UP, state.current.status)
        assertEquals(at(1), state.current.lastCompleted?.recordedAt)
        assertEquals(at(2), state.current.lastSkipped?.recordedAt)
    }

    @Test
    fun stateUsesLatestCompletedAndLatestSkipped() = runBlocking {
        save(completed(recordedAt = at(1)))
        save(skipped(reason = SkipReason.BUDGET, recordedAt = at(2)))
        save(completed(outcome = ProbeOutcome.Failed(FailureReason.DNS), recordedAt = at(3)))
        save(skipped(reason = SkipReason.COOLDOWN, recordedAt = at(4)))

        val state = loadState()
        assertEquals(ProbeStatus.DOWN, state.current.status)
        assertEquals(at(3), state.current.lastCompleted?.recordedAt)
        assertEquals(at(4), state.current.lastSkipped?.recordedAt)
    }

    @Test
    fun statusMapsCompletedOutcomes() = runBlocking {
        val key = StorageFixtures.tcp.key
        save(completed(outcome = ProbeOutcome.Failed(FailureReason.TIMEOUT), recordedAt = at(1)))
        assertEquals(ProbeStatus.DOWN, loadState(key).current.status)

        save(
            completed(
                outcome = ProbeOutcome.Inconclusive(InconclusiveReason.OS_LIMITATION),
                recordedAt = at(2),
            ),
        )
        assertEquals(ProbeStatus.PENDING, loadState(key).current.status)

        save(
            completed(
                outcome = ProbeOutcome.Restricted(RestrictionReason.RATE_LIMITED),
                recordedAt = at(3),
            ),
        )
        assertEquals(ProbeStatus.PENDING, loadState(key).current.status)

        save(completed(outcome = ProbeOutcome.Matched, recordedAt = at(4)))
        val matched = loadState(key)
        assertEquals(ProbeStatus.UP, matched.current.status)
        assertEquals(ProbeLifecycle.IDLE, matched.current.lifecycle)
    }

    @Test
    fun networkIdNullTreatsNetworklessRowsAsCurrent() = runBlocking {
        val key = StorageFixtures.tcp.key
        save(skipped(key = key, network = null, reason = SkipReason.NO_NETWORK, recordedAt = at(1)))
        save(skipped(key = key, network = null, reason = SkipReason.UNSUPPORTED, recordedAt = at(2)))

        val state = loadState(key, networkId = null)
        assertEquals(ProbeStatus.UNKNOWN, state.current.status)
        assertNull(state.current.lastCompleted)
        assertEquals(at(2), state.current.lastSkipped?.recordedAt)
        assertNull(state.networklessSkipped)
    }

    @Test
    fun recentResultsAreNewestFirstAndLimited() = runBlocking {
        val key = StorageFixtures.tcp.key
        save(completed(recordedAt = at(1)))
        save(skipped(network = null, reason = SkipReason.NO_NETWORK, recordedAt = at(2)))
        save(completed(recordedAt = at(3)))
        save(completed(recordedAt = at(4)))
        save(completed(network = NetworkId("wifi-2"), recordedAt = at(5)))

        val recent = history.observeRecent(key, StorageFixtures.networkId, includeNetworkless = true, limit = 3)
            .first()
        assertEquals(listOf(at(4), at(3), at(2)), recent.map { it.recordedAt })

        val withoutNetworkless =
            history.observeRecent(key, StorageFixtures.networkId, includeNetworkless = false, limit = 10)
                .first()
        assertEquals(listOf(at(4), at(3), at(1)), withoutNetworkless.map { it.recordedAt })

        val networklessOnly = history.observeRecent(key, networkId = null, includeNetworkless = true, limit = 10)
            .first()
        assertEquals(listOf(at(2)), networklessOnly.map { it.recordedAt })
    }

    private suspend fun loadState(
        key: ProbeKey = StorageFixtures.tcp.key,
        networkId: NetworkId? = StorageFixtures.networkId,
        includeNetworkless: Boolean = true,
    ): ProbeHistoryState =
        history.observeState(setOf(key), networkId, includeNetworkless).first().getValue(key)

    private suspend fun save(result: ProbeResult) {
        results.saveResult(result, result.context.networkId?.let { StorageFixtures.network(id = it) })
    }

    private fun completed(
        key: ProbeKey = StorageFixtures.tcp.key,
        network: NetworkId = StorageFixtures.networkId,
        outcome: ProbeOutcome = ProbeOutcome.Matched,
        recordedAt: Instant,
    ): ProbeResult.Completed = ProbeResult.Completed(
        context = ProbeContext(key, network),
        recordedAt = recordedAt,
        timing = ProbeTiming(120.milliseconds),
        outcome = outcome,
    )

    private fun skipped(
        key: ProbeKey = StorageFixtures.tcp.key,
        network: NetworkId? = StorageFixtures.networkId,
        reason: SkipReason,
        recordedAt: Instant,
    ): ProbeResult.Skipped = ProbeResult.Skipped(
        context = ProbeContext(key, network),
        recordedAt = recordedAt,
        reason = reason,
    )

    private fun at(offsetSeconds: Long): Instant =
        Instant.parse("2026-11-01T10:00:00Z").plusSeconds(offsetSeconds)
}
