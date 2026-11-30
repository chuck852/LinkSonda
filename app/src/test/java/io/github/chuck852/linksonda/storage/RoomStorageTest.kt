package io.github.chuck852.linksonda.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.CompositeComponent
import io.github.chuck852.linksonda.domain.CompositeCost
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositePlan
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeUnmeasured
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.addOrReplaceProbe
import io.github.chuck852.linksonda.domain.copyMonitoringProfile
import io.github.chuck852.linksonda.domain.diagnosticVersion
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeRevision
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ProfileTemplateLink
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomStorageTest {
    private lateinit var context: Context
    private lateinit var database: LinkSondaDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, LinkSondaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun profileCrudRoundTripsRelationsAndRevisions() = runBlocking {
        val repository = RoomProfileRepository(database, clock = fixedClock)
        val profile = StorageFixtures.profile()

        repository.saveProfile(profile)
        assertEquals(listOf(profile), repository.observeProfiles().first())

        val renamed = profile.copy(name = "Home updated")
        repository.saveProfile(renamed)
        assertEquals(listOf(renamed), repository.observeProfiles().first())

        val changedTcp = StorageFixtures.tcp.update(
            name = "TCP",
            request = ProbeRequest.TcpConnect(SocketEndpoint("example.net", 8443)),
        )
        repository.saveProfile(
            profile.copy(
                preset = profile.preset.copy(
                    probes = listOf(changedTcp, StorageFixtures.tls, StorageFixtures.dns),
                ),
            ),
        )
        val stored = repository.observeProfiles().first().single()
        assertEquals(ProbeRevision(2), stored.preset.probes.first { it.id == ProbeId("tcp-1") }.revision)
        assertEquals("example.net", (stored.preset.probes.first().request as ProbeRequest.TcpConnect).endpoint.host)

        repository.deleteProfile(ProfileId("profile-1"))
        assertEquals(emptyList<Any>(), repository.observeProfiles().first())
    }

    @Test
    fun staleAndConflictingRevisionsAreRejected() {
        runBlocking {
            val repository = RoomProfileRepository(database, clock = fixedClock)
            val profile = StorageFixtures.profile()
            repository.saveProfile(profile)

            val changedTcp = StorageFixtures.tcp.update(
                request = ProbeRequest.TcpConnect(SocketEndpoint("example.net", 8443)),
            )
            repository.saveProfile(
                profile.copy(
                    preset = profile.preset.copy(
                        probes = listOf(changedTcp, StorageFixtures.tls, StorageFixtures.dns),
                    ),
                ),
            )

            val stale = profile.copy(
                preset = profile.preset.copy(
                    probes = listOf(StorageFixtures.tcp, StorageFixtures.tls, StorageFixtures.dns),
                ),
            )
            assertThrows(StaleProbeRevisionException::class.java) {
                runBlocking { repository.saveProfile(stale) }
            }

            val conflicting = profile.copy(
                preset = profile.preset.copy(
                    probes = listOf(
                        StorageFixtures.tcp.update(
                            request = ProbeRequest.TcpConnect(SocketEndpoint("other.example", 443)),
                        ),
                        StorageFixtures.tls,
                        StorageFixtures.dns,
                    ),
                ),
            )
            assertThrows(ConflictingProbeRevisionException::class.java) {
                runBlocking { repository.saveProfile(conflicting) }
            }
        }
    }

    @Test
    fun resultsAndIncidentsRoundTrip() = runBlocking {
        val repository = RoomResultRepository(database)
        val network = StorageFixtures.network()
        val result = StorageFixtures.completed()
        val incident = StorageFixtures.incident(recoveredAt = Instant.parse("2026-11-01T11:00:00Z"))

        repository.saveResult(result, network)
        repository.saveIncident(incident, network)

        assertEquals(listOf(result), repository.observeResults(result.context).first())
        assertEquals(
            listOf(incident),
            repository.observeIncidents(StorageFixtures.profileId, StorageFixtures.networkId).first(),
        )

        val skipped = ProbeResult.Skipped(
            context = ProbeContext(StorageFixtures.tcp.key, null),
            recordedAt = Instant.parse("2026-11-01T10:00:02Z"),
            reason = SkipReason.NO_NETWORK,
        )
        repository.saveResult(skipped, null)
        assertEquals(listOf(skipped), repository.observeResults(skipped.context).first())
    }

    @Test
    fun networkSnapshotIsStoredOncePerId() = runBlocking {
        val repository = RoomResultRepository(database)
        repository.saveResult(StorageFixtures.completed(), StorageFixtures.network())
        repository.saveResult(
            StorageFixtures.completed(recordedAt = Instant.parse("2026-11-01T10:00:02Z")),
            StorageFixtures.network(capturedAt = Instant.parse("2026-11-01T10:05:00Z")),
        )

        assertEquals(1, database.networkSnapshotDao().count())
    }

    @Test
    fun resultAndIncidentRequireTheirMatchingNetworkSnapshot() {
        val repository = RoomResultRepository(database)
        val result = StorageFixtures.completed()
        val otherNetwork = StorageFixtures.network(id = NetworkId("other"))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.saveResult(result, null) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.saveResult(result, otherNetwork) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.saveIncident(StorageFixtures.incident(), otherNetwork) }
        }
    }

    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-11-01T12:00:00Z"), ZoneOffset.UTC)

    @Test
    fun databaseReopensOnDiskWithTheSameRecords() {
        runBlocking {
            val file = context.getDatabasePath("reopen-test.db")
            context.deleteDatabase("reopen-test.db")
            val first = Room.databaseBuilder(context, LinkSondaDatabase::class.java, "reopen-test.db").build()
            first.profileDao().upsert(ProfileEntity("p", "P", "id", "P", 1, 1, 1, 1, false, null, 1))
            first.close()

            val second = Room.databaseBuilder(context, LinkSondaDatabase::class.java, "reopen-test.db").build()
            assertNotNull(second.profileDao().find("p"))
            second.close()
            context.deleteDatabase(file.name)
        }
    }

    @Test
    fun togglingNotifiesObserversAndPreservesMembershipAcrossStaleProfileSaves() = runBlocking {
        val repository = RoomProfileRepository(database, clock = fixedClock)
        val profile = StorageFixtures.profile()
        val tcp = StorageFixtures.tcp
        val otherProfile = profile.copy(id = ProfileId("independent"), name = "Independent")
        repository.saveProfile(profile)
        repository.saveProfile(otherProfile)

        val disabledProfile = withTimeout(5_000) {
            val firstEmission = CompletableDeferred<Unit>()
            val changed = async {
                repository.observeProfiles().first { profiles ->
                    firstEmission.complete(Unit)
                    profiles.any { it.id == profile.id && tcp.id in it.disabledProbeIds }
                }
            }
            firstEmission.await()
            assertTrue(repository.setProbeEnabled(profile.id, tcp.id, enabled = false))
            changed.await().first { it.id == profile.id }
        }
        assertEquals(profile.copy(disabledProbeIds = setOf(tcp.id)), disabledProfile)
        assertEquals(true, repository.probeEnabled(otherProfile.id, tcp.id))

        repository.saveProfile(profile.copy(name = "Edited from an older UI snapshot"))
        assertEquals(false, repository.probeEnabled(profile.id, tcp.id))
        assertTrue(repository.setProbeEnabled(profile.id, tcp.id, enabled = true))
        assertEquals(true, repository.probeEnabled(profile.id, tcp.id))
        assertNull(repository.probeEnabled(profile.id, ProbeId("missing")))
        assertFalse(repository.setProbeEnabled(profile.id, ProbeId("missing"), enabled = false))
    }

    @Test
    fun migrationKeepsVersionOneProfilesAndHistoryAndPersistsTheToggle() = runBlocking {
        val databaseName = "profile-switch-migration.db"
        context.deleteDatabase(databaseName)
        val profile = StorageFixtures.profile()
        val tcp = StorageFixtures.tcp
        val result = StorageFixtures.completed()
        try {
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                createSchema(legacy, version = 1)
                seedProfile(legacy, profile, result)
            }

            fun openMigrated() = Room.databaseBuilder(context, LinkSondaDatabase::class.java, databaseName)
                .addMigrations(
                    LinkSondaDatabase.MIGRATION_1_2, LinkSondaDatabase.MIGRATION_2_3,
                    LinkSondaDatabase.MIGRATION_3_4, LinkSondaDatabase.MIGRATION_4_5, LinkSondaDatabase.MIGRATION_5_6,
                )
                .build()

            val migrated = openMigrated()
            try {
                val profiles = RoomProfileRepository(migrated)
                assertEquals(listOf(profile), profiles.observeProfiles().first())
                assertEquals(true, profiles.probeEnabled(profile.id, tcp.id))
                assertEquals(listOf(result), RoomResultRepository(migrated).observeResults(result.context).first())
                assertTrue(profiles.setProbeEnabled(profile.id, tcp.id, enabled = false))
            } finally {
                migrated.close()
            }

            val reopened = openMigrated()
            try {
                val profiles = RoomProfileRepository(reopened)
                assertEquals(listOf(profile.copy(disabledProbeIds = setOf(tcp.id))), profiles.observeProfiles().first())
                assertEquals(listOf(result), RoomResultRepository(reopened).observeResults(result.context).first())
                assertTrue(profiles.setProbeEnabled(profile.id, tcp.id, enabled = true))
                assertEquals(listOf(profile), profiles.observeProfiles().first())
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun versionFourMigrationKeepsHistoryAndControlRoleSurvivesReopenAndCopy() = runBlocking {
        val name = "profile-role-migration.db"
        val original = StorageFixtures.profile()
        val tcp = StorageFixtures.tcp
        val legacyResult = StorageFixtures.completed()
        val copiedId = ProfileId("role-copy")
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, LinkSondaDatabase::class.java, name)
            .addMigrations(LinkSondaDatabase.MIGRATION_4_5, LinkSondaDatabase.MIGRATION_5_6)
            .build()
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                createSchema(legacy, version = 4)
                seedProfile(legacy, original, legacyResult)
                legacy.execSQL("UPDATE profile_probes SET enabled = 0 WHERE probe_id = ?", arrayOf(StorageFixtures.dns.id.value))
            }
            val migrated = original.copy(disabledProbeIds = setOf(StorageFixtures.dns.id))
            val promoted = migrated.addOrReplaceProbe(tcp, "Web", networkControl = true)
            val revisedVersion = promoted.diagnosticVersion()
            assertTrue(migrated.diagnosticVersion() != revisedVersion)
            assertEquals(tcp.key, promoted.preset.probes.first().key)
            val upgraded = open()
            try {
                val profiles = RoomProfileRepository(upgraded)
                assertEquals(migrated, profiles.readProfile(original.id))
                assertEquals(listOf(legacyResult), RoomResultRepository(upgraded).observeResults(legacyResult.context).first())
                profiles.saveProfile(promoted)
                profiles.saveProfile(copyMonitoringProfile(requireNotNull(profiles.readProfile(original.id)), copiedId, "Copy"))
            } finally {
                upgraded.close()
            }
            val reopened = open()
            try {
                val profiles = RoomProfileRepository(reopened)
                val restored = requireNotNull(profiles.readProfile(original.id))
                val copy = requireNotNull(profiles.readProfile(copiedId))
                assertEquals(promoted, restored)
                assertEquals(revisedVersion, restored.diagnosticVersion())
                assertEquals(setOf(copy.preset.probes.first().id), copy.networkControlProbeIds)
                assertTrue(tcp.id !in copy.networkControlProbeIds)
                assertEquals(tcp.request, copy.preset.probes.first().request)
                assertEquals(listOf(legacyResult), RoomResultRepository(reopened).observeResults(legacyResult.context).first())
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun v5MigrationPreservesHistoryAndCompositeProfilesAndReportsSurviveReopen() = runBlocking {
        val name = "composite-migration.db"
        val original = StorageFixtures.profile()
        val tcp = StorageFixtures.tcp
        val oldResult = StorageFixtures.completed()
        val network = StorageFixtures.network()
        val point = MeasurementPoint(MeasurementOrigin.ANDROID, "local")
        val session = DiagnosticSession(
            id = "composite-test",
            startedAt = network.capturedAt,
            point = point,
            profileId = original.id,
            profileVersion = original.diagnosticVersion(),
            catalogVersion = "test-1",
            network = network,
            networkSessionId = "wifi-session",
            mode = ProbeMode.MANUAL,
        )
        val snapshot = CompositePlan(
            profileName = original.name,
            mode = CompositeRunMode.BASIC,
            components = listOf(
                CompositeComponent(tcp.key, tcp.name, "Web", true),
                CompositeComponent(StorageFixtures.dns.key, StorageFixtures.dns.name, null, true),
            ),
            cost = CompositeCost(1, 5000, 0),
        )
        val report = CompositeRunRecord(session, snapshot, CompositeRunState.RUNNING)
        val result = oldResult.copy(diagnosticSession = session, networkAtRun = network, executionMode = ProbeMode.MANUAL)
        val fromOtherPoint = result.copy(diagnosticSession = session.copy(point = point.copy(id = "different")))
        fun open() = Room.databaseBuilder(context, LinkSondaDatabase::class.java, name)
            .addMigrations(LinkSondaDatabase.MIGRATION_5_6)
            .build()
        context.deleteDatabase(name)
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                createSchema(legacy, version = 5)
                seedProfile(legacy, original, oldResult)
                legacy.execSQL("UPDATE profile_probes SET network_control = 1 WHERE probe_id = ?", arrayOf(tcp.id.value))
            }
            val upgraded = open()
            try {
                val profiles = RoomProfileRepository(upgraded)
                val restored = requireNotNull(profiles.readProfile(original.id))
                assertEquals(original.copy(networkControlProbeIds = setOf(tcp.id)), restored)
                val observations = RoomResultRepository(upgraded)
                assertEquals(listOf(oldResult), observations.observeResults(oldResult.context).first())
                val composite = restored.copy(
                    name = "Edited instance",
                    template = ProfileTemplateLink("template-1", 2, mapOf("web" to tcp.id)),
                    extendedProbeIds = setOf(StorageFixtures.dns.id),
                )
                profiles.saveProfile(composite)
                profiles.saveProfile(copyMonitoringProfile(composite, ProfileId("new-instance"), "Copy"))
                val reports = RoomCompositeRunRepository(upgraded)
                reports.save(report)
                observations.saveResult(result, network)
                observations.saveResult(fromOtherPoint, network)
                assertEquals(listOf(result), reports.observeRecent().first().single().results)
            } finally {
                upgraded.close()
            }
            val reopened = open()
            try {
                val profiles = RoomProfileRepository(reopened)
                val restored = requireNotNull(profiles.readProfile(original.id))
                assertEquals(2, restored.template?.version)
                assertEquals(setOf(tcp.id), restored.networkControlProbeIds)
                assertEquals(setOf(StorageFixtures.dns.id), restored.extendedProbeIds)
                val copied = requireNotNull(profiles.readProfile(ProfileId("new-instance")))
                assertEquals(copied.preset.probes.first().id, copied.template?.components?.get("web"))
                assertEquals(setOf(copied.preset.probes.last().id), copied.extendedProbeIds)
                val reports = RoomCompositeRunRepository(reopened)
                val saved = reports.observeRecent().first().single()
                assertEquals(CompositeRunState.INTERRUPTED, saved.record.state)
                assertEquals(
                    listOf(CompositeUnmeasured(StorageFixtures.dns.key, CompositeOmission.EXECUTOR_LOST)),
                    saved.record.unmeasured,
                )
                assertEquals(original.name, saved.record.plan.profileName)
                assertEquals(listOf(result), saved.results)
                HistoryMaintenance(reopened).clearHistory()
                assertTrue(reports.observeRecent().first().isEmpty())
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun createSchema(db: SQLiteDatabase, version: Int) {
        val schemaPath = "schemas/${LinkSondaDatabase::class.java.name}/$version.json"
        val schemaFile = sequenceOf(File(schemaPath), File("app", schemaPath)).first(File::isFile)
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
        val entities = schema.getJSONArray("entities")
        for (index in 0 until entities.length()) {
            val entity = entities.getJSONObject(index)
            val table = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            val indices = entity.optJSONArray("indices") ?: continue
            for (indexPosition in 0 until indices.length()) {
                val createIndex = indices.getJSONObject(indexPosition).getString("createSql")
                db.execSQL(createIndex.replace("\${TABLE_NAME}", table))
            }
        }
        val setup = schema.getJSONArray("setupQueries")
        for (index in 0 until setup.length()) db.execSQL(setup.getString(index))
        db.version = version
        db.setForeignKeyConstraintsEnabled(true)
    }

    private fun seedProfile(
        db: SQLiteDatabase,
        profile: MonitoringProfile,
        result: ProbeResult.Completed,
    ) {
        val converters = StorageConverters()
        db.execSQL(
            "INSERT INTO profiles VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                profile.id.value, profile.name, profile.preset.id, profile.preset.name,
                profile.schedule.interval.inWholeMilliseconds, profile.schedule.maxConcurrentProbes,
                profile.thresholds.consecutiveFailures, profile.thresholds.consecutiveSuccesses,
                if (profile.notifications.enabled) 1 else 0,
                profile.notifications.repeatInterval?.inWholeMilliseconds, fixedClock.millis(),
            ),
        )
        profile.preset.probes.forEachIndexed { position, probe ->
            db.execSQL(
                "INSERT INTO probe_configs VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    probe.id.value, probe.revision.value, probe.name, converters.requestToString(probe.request),
                    probe.timeout.inWholeMilliseconds,
                ),
            )
            db.execSQL(
                "INSERT INTO profile_probes (profile_id, probe_id, revision, position) VALUES (?, ?, ?, ?)",
                arrayOf<Any?>(profile.id.value, probe.id.value, probe.revision.value, position),
            )
        }
        profile.groups.forEachIndexed { position, group ->
            db.execSQL("INSERT INTO probe_groups VALUES (?, ?, ?)", arrayOf<Any?>(profile.id.value, group.name, position))
            group.probeIds.forEach { probeId ->
                db.execSQL(
                    "INSERT INTO probe_group_members VALUES (?, ?, ?)",
                    arrayOf<Any?>(profile.id.value, group.name, probeId.value),
                )
            }
        }
        val legacyResult = JSONObject(converters.resultToString(result)).apply {
            remove("diagnosticSession")
            remove("diagnosticFacts")
        }
        db.execSQL(
            "INSERT INTO probe_results (probe_id, revision, network_id, recorded_at, result) VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                result.context.probe.id.value, result.context.probe.revision.value,
                result.context.networkId?.value, result.recordedAt.toEpochMilli(), legacyResult.toString(),
            ),
        )
    }
}
