package io.github.chuck852.linksonda.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.ProbeStatusObservation
import io.github.chuck852.linksonda.domain.ProbeStatusReduction
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.reduceProbeStatus
import java.io.File
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomProbeStatusTest {
    private val start = Instant.parse("2026-11-29T17:00:00Z")
    private val network = StorageFixtures.network(start)
    private val profile = StorageFixtures.profile().copy(schedule = MonitoringSchedule(30.seconds, 2))
    private val tcp = StorageFixtures.tcp
    private lateinit var context: Context
    private lateinit var database: LinkSondaDatabase
    private lateinit var profiles: RoomProfileRepository
    private lateinit var results: RoomResultRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, LinkSondaDatabase::class.java).build()
        profiles = RoomProfileRepository(database)
        results = RoomResultRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun eventTimeFoldRestoresTheSameDownAfterDatabaseReopenAndRepeatedEmissions() = runBlocking {
        val name = "probe-status-reopen.db"
        context.deleteDatabase(name)
        val observations = listOf(failure(0), failure(50), failure(100))
        var sequential: ProbeStatusReduction? = null
        for ((index, observation) in observations.withIndex()) {
            sequential = reduceProbeStatus(
                previous = sequential,
                context = observation.context,
                thresholds = profile.thresholds,
                now = observation.recordedAt,
                freshFor = 60.seconds,
                observation = ProbeStatusObservation(index + 1L, observation),
            )
        }
        val expected = evaluate(requireNotNull(sequential), now = 101)
        assertEquals(ProbeStatus.DOWN, expected.confirmedStatus)
        assertEquals(ProbeFreshness.FRESH, expected.evidenceFreshness)

        try {
            withDiskDatabase(name) { first ->
                RoomProfileRepository(first).saveProfile(profile)
                val writer = RoomResultRepository(first)
                val run = requireNotNull(writer.statusRun(profile.id, tcp.key))
                observations.forEach { writer.record(run, it) }
            }
            withDiskDatabase(name) { reopened ->
                val reader = RoomResultRepository(reopened)
                val flow = reader.observeStatus(profile.id, SESSION, network.id)
                assertEquals(expected, evaluate(flow.first().reductions.getValue(tcp.key), now = 101))
                assertEquals(expected, evaluate(flow.first().reductions.getValue(tcp.key), now = 101))

                val invalidated = withTimeout(5_000) {
                    val subscribed = CompletableDeferred<Unit>()
                    val awaiting = async { flow.onEach { subscribed.complete(Unit) }.drop(1).first() }
                    subscribed.await()
                    // A raw history invalidation can repeat the same status checkpoint.
                    reader.saveResult(failure(101, config = StorageFixtures.tls), network)
                    awaiting.await()
                }
                assertEquals(expected, evaluate(invalidated.reductions.getValue(tcp.key), now = 101))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun equalTimestampsUseInsertOrderAndRegressedTimeOnlyAdvancesTheCursor() = runBlocking {
        profiles.saveProfile(profile)
        val run = currentRun()
        val atFifty = failure(50, reason = FailureReason.REFUSED)
        val regressed = failure(49, reason = FailureReason.UNREACHABLE)
        results.record(run, failure(0))
        results.record(run, atFifty)
        results.record(run, regressed)

        val checkpoint = current()
        val intermediate = evaluate(checkpoint, now = 50)
        assertEquals(ProbeStatus.PENDING, intermediate.state.status)
        assertEquals(ProbeStatus.UNKNOWN, intermediate.confirmedStatus)
        assertEquals(atFifty, intermediate.state.lastCompleted)
        assertEquals(2, intermediate.failures)
        assertEquals(3L, intermediate.lastSequence)
        assertTrue(regressed in results.observeResults(regressed.context).first())

        val sameTime = failure(50, reason = FailureReason.TCP)
        results.record(run, sameTime)
        val final = evaluate(current(), now = 51)
        assertEquals(ProbeStatus.DOWN, final.confirmedStatus)
        assertEquals(sameTime, final.state.lastCompleted)
        assertEquals(4L, final.lastSequence)
        assertEquals(4, results.observeResults(sameTime.context).first().size)
    }

    @Test
    fun recoveringStateIsPersistedWithoutReemittingRecovery() = runBlocking {
        val thresholds = AlertThresholds(consecutiveFailures = 1, consecutiveSuccesses = 2)
        profiles.saveProfile(profile.copy(thresholds = thresholds))
        val run = currentRun()
        val observations = listOf(failure(0), match(1), match(2))
        var sequential: ProbeStatusReduction? = null
        for ((index, observation) in observations.withIndex()) {
            sequential = reduceProbeStatus(
                previous = sequential,
                context = observation.context,
                thresholds = thresholds,
                now = observation.recordedAt,
                freshFor = run.freshFor,
                observation = ProbeStatusObservation(index + 1L, observation),
            )
            results.record(run, observation)
            assertNull(current().recovery)
        }
        val direct = requireNotNull(sequential)
        assertNotNull(direct.recovery)
        assertEquals(ProbeStatus.UP, current().confirmedStatus)
        assertEquals(
            evaluate(direct, now = 3, thresholds = thresholds),
            evaluate(current(), now = 3, thresholds = thresholds),
        )
        assertNull(current().recovery)
    }

    @Test
    fun profileMembershipEpochExcludesRunsAdmittedBeforeTogglePolicyOrRevisionChanges() = runBlocking {
        val independent = profile.copy(id = ProfileId("other-profile"), name = "Other")
        profiles.saveProfile(profile)
        profiles.saveProfile(independent)
        val originalRun = currentRun()
        val independentRun = requireNotNull(results.statusRun(independent.id, tcp.key))
        for (second in 0L..2L) results.record(originalRun, failure(second))
        results.record(independentRun, match(2))
        assertEquals(ProbeStatus.DOWN, current().confirmedStatus)
        assertEquals(ProbeStatus.UP, current(profileId = independent.id).confirmedStatus)
        val originalProjection = results.observeStatus(profile.id, SESSION, network.id).first()

        assertTrue(profiles.setProbeEnabled(profile.id, tcp.id, enabled = false))
        assertNull(results.statusRun(profile.id, tcp.key))
        results.record(originalRun, match(3))
        assertEmptyStatus()
        assertTrue(profiles.setProbeEnabled(profile.id, tcp.id, enabled = true))
        val enabledRun = currentRun()
        assertNotEquals(originalRun.epoch, enabledRun.epoch)
        val reenabledProfile = profiles.observeStoredProfiles().first().single { it.definition.id == profile.id }
        assertTrue(requireNotNull(originalProjection.forProfile(reenabledProfile)).reductions.isEmpty())
        results.record(originalRun, failure(4))
        assertEmptyStatus()
        results.record(enabledRun, failure(5))
        assertEquals(ProbeStatus.PENDING, current().state.status)
        assertEquals(ProbeStatus.UNKNOWN, current().confirmedStatus)

        val changedPolicy = profile.copy(thresholds = AlertThresholds(1, 2))
        profiles.saveProfile(changedPolicy)
        val policyRun = currentRun()
        assertNotEquals(enabledRun.epoch, policyRun.epoch)
        results.record(enabledRun, match(6))
        assertEmptyStatus()
        results.record(policyRun, failure(7))
        assertEquals(ProbeStatus.DOWN, current().confirmedStatus)

        val newTcp = tcp.update(timeout = 10.seconds)
        profiles.saveProfile(
            changedPolicy.copy(preset = changedPolicy.preset.copy(
                probes = changedPolicy.preset.probes.map { if (it.key == tcp.key) newTcp else it },
            )),
        )
        assertNull(results.statusRun(profile.id, tcp.key))
        val revisionRun = currentRun(newTcp)
        assertNotEquals(policyRun.epoch, revisionRun.epoch)
        results.record(policyRun, failure(8))
        assertEmptyStatus()
        results.record(revisionRun, match(9, newTcp))
        assertEquals(ProbeStatus.UP, current(config = newTcp).confirmedStatus)
        assertEquals(ProbeStatus.UP, current(profileId = independent.id).confirmedStatus)
        assertEquals(
            setOf(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L),
            results.observeResults(failure(0).context).first().map { it.recordedAt.epochSecond - start.epochSecond }.toSet(),
        )
    }

    @Test
    fun sameFingerprintInANewSessionStartsAFreshSeriesAndRejectsLateOldStatus() = runBlocking {
        profiles.saveProfile(profile)
        val run = currentRun()
        for (second in 0L..2L) results.record(run, failure(second))
        assertEquals(ProbeStatus.DOWN, current().confirmedStatus)
        val nextSession = "next-session"
        assertTrue(results.observeStatus(profile.id, nextSession, network.id).first().reductions.isEmpty())
        results.record(run, match(3), session = nextSession)
        results.record(run, failure(4), activeSession = nextSession)
        assertEquals(ProbeStatus.UP, current(session = nextSession).confirmedStatus)
        assertEquals(match(3), current(session = nextSession).state.lastCompleted)
        assertEmptyStatus()
        assertEquals(5, results.observeResults(failure(0).context).first().size)
    }

    @Test
    fun historicalNetworkFactsStayAttachedToTheResultWhenTheLatestSnapshotChanges() = runBlocking {
        profiles.saveProfile(profile)
        val run = currentRun()
        val initial = network.copy(metered = false)
        val later = network.copy(
            capturedAt = start.plusSeconds(1),
            metered = true,
            validation = io.github.chuck852.linksonda.domain.NetworkValidation.UNVALIDATED,
        )
        val first = match(0).copy(networkAtRun = null)
        val second = match(1).copy(networkAtRun = null)
        results.saveRun(ProbeExecutionOutcome(first, initial, SESSION), run, ProbeMode.BACKGROUND) { SESSION }
        results.saveRun(ProbeExecutionOutcome(second, later, SESSION), run, ProbeMode.MANUAL) { SESSION }

        val historical = results.observeResults(first.context).first()
        assertEquals(listOf(later, initial), historical.map { it.networkAtRun })
        assertEquals(listOf(ProbeMode.MANUAL, ProbeMode.BACKGROUND), historical.map { it.executionMode })
        assertEquals(listOf(second.recordedAt, first.recordedAt), historical.map { it.recordedAt })
    }

    @Test
    fun versionTwoMigrationPreservesDisabledMembershipAndRawHistory() = runBlocking {
        val name = "probe-status-v2-migration.db"
        context.deleteDatabase(name)
        val disabled = profile.copy(
            disabledProbeIds = setOf(tcp.id),
            preset = profile.preset.copy(probes = listOf(tcp)),
            groups = emptyList(),
        )
        val legacyResult = failure(0).copy(networkAtRun = null)
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                createVersionTwoSchema(legacy)
                seedVersionTwoProfile(legacy, disabled, legacyResult)
            }
            withDiskDatabase(name) { migrated ->
                val profileReader = RoomProfileRepository(migrated)
                val resultReader = RoomResultRepository(migrated)
                assertEquals(listOf(disabled), profileReader.observeProfiles().first())
                assertEquals(listOf(legacyResult), resultReader.observeResults(legacyResult.context).first())
                assertNull(resultReader.statusRun(disabled.id, tcp.key))
                assertTrue(resultReader.observeStatus(disabled.id, SESSION, network.id).first().reductions.isEmpty())
                assertTrue(profileReader.setProbeEnabled(disabled.id, tcp.id, enabled = true))
                val run = requireNotNull(resultReader.statusRun(disabled.id, tcp.key))
                val newest = failure(1)
                resultReader.record(run, newest)
                val checkpoint = resultReader.observeStatus(disabled.id, SESSION, network.id).first().reductions.getValue(tcp.key)
                assertEquals(1, checkpoint.failures)
                assertEquals(listOf(newest, legacyResult), resultReader.observeResults(legacyResult.context).first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun withDiskDatabase(name: String, block: suspend (LinkSondaDatabase) -> Unit) {
        val opened = Room.databaseBuilder(context, LinkSondaDatabase::class.java, name)
            .addMigrations(
                LinkSondaDatabase.MIGRATION_2_3, LinkSondaDatabase.MIGRATION_3_4,
                LinkSondaDatabase.MIGRATION_4_5, LinkSondaDatabase.MIGRATION_5_6,
            )
            .build()
        try {
            block(opened)
        } finally {
            opened.close()
        }
    }

    private suspend fun currentRun(config: ProbeConfig = tcp) = requireNotNull(results.statusRun(profile.id, config.key))

    private suspend fun current(
        config: ProbeConfig = tcp,
        profileId: ProfileId = profile.id,
        session: String = SESSION,
    ) = results.observeStatus(profileId, session, network.id).first().reductions.getValue(config.key)

    private suspend fun assertEmptyStatus() {
        assertTrue(results.observeStatus(profile.id, SESSION, network.id).first().reductions.isEmpty())
    }

    private suspend fun RoomResultRepository.record(
        run: ProbeStatusRun,
        result: ProbeResult,
        session: String = SESSION,
        activeSession: String = session,
    ) = saveRun(ProbeExecutionOutcome(result, network, session), run) { activeSession }

    private fun match(second: Long, config: ProbeConfig = tcp) =
        StorageFixtures.completed(config, start.plusSeconds(second)).copy(networkAtRun = network)

    private fun failure(
        second: Long,
        reason: FailureReason = FailureReason.TIMEOUT,
        config: ProbeConfig = tcp,
    ) = match(second, config).copy(outcome = ProbeOutcome.Failed(reason))

    private fun evaluate(
        checkpoint: ProbeStatusReduction,
        now: Long,
        thresholds: AlertThresholds = profile.thresholds,
    ) = reduceProbeStatus(
        previous = checkpoint,
        context = checkpoint.state.context,
        thresholds = thresholds,
        now = start.plusSeconds(now),
        freshFor = 60.seconds,
    )

    private fun createVersionTwoSchema(db: SQLiteDatabase) {
        val schemaPath = "schemas/${LinkSondaDatabase::class.java.name}/2.json"
        val schema = sequenceOf(File(schemaPath), File("app", schemaPath)).first(File::isFile)
        val databaseSchema = JSONObject(schema.readText()).getJSONObject("database")
        val entities = databaseSchema.getJSONArray("entities")
        for (index in 0 until entities.length()) {
            val entity = entities.getJSONObject(index)
            val table = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            val indices = entity.optJSONArray("indices") ?: continue
            for (position in 0 until indices.length()) {
                db.execSQL(indices.getJSONObject(position).getString("createSql").replace("\${TABLE_NAME}", table))
            }
        }
        val setup = databaseSchema.getJSONArray("setupQueries")
        for (index in 0 until setup.length()) db.execSQL(setup.getString(index))
        db.version = 2
        db.setForeignKeyConstraintsEnabled(true)
    }

    private fun seedVersionTwoProfile(
        db: SQLiteDatabase,
        legacyProfile: MonitoringProfile,
        result: ProbeResult.Completed,
    ) {
        val converters = StorageConverters()
        db.execSQL(
            "INSERT INTO profiles VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                legacyProfile.id.value, legacyProfile.name, legacyProfile.preset.id, legacyProfile.preset.name,
                legacyProfile.schedule.interval.inWholeMilliseconds, legacyProfile.schedule.maxConcurrentProbes,
                legacyProfile.thresholds.consecutiveFailures, legacyProfile.thresholds.consecutiveSuccesses,
                1, legacyProfile.notifications.repeatInterval?.inWholeMilliseconds, start.toEpochMilli(),
            ),
        )
        db.execSQL(
            "INSERT INTO probe_configs VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any?>(tcp.id.value, tcp.revision.value, tcp.name, converters.requestToString(tcp.request), tcp.timeout.inWholeMilliseconds),
        )
        db.execSQL(
            "INSERT INTO profile_probes (profile_id, probe_id, revision, position, enabled) VALUES (?, ?, ?, 0, 0)",
            arrayOf<Any?>(legacyProfile.id.value, tcp.id.value, tcp.revision.value),
        )
        db.execSQL(
            "INSERT INTO network_snapshots VALUES (?, ?, 'WIFI', 'IPV4', 'VALIDATED')",
            arrayOf<Any?>(network.id.value, network.capturedAt.toEpochMilli()),
        )
        db.execSQL(
            "INSERT INTO probe_results (probe_id, revision, network_id, recorded_at, result) VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any?>(tcp.id.value, tcp.revision.value, network.id.value, result.recordedAt.toEpochMilli(), JSONObject(converters.resultToString(result)).apply { remove("networkAtRun") }.toString()),
        )
    }

    private companion object {
        const val SESSION = "wifi-session"
    }
}
