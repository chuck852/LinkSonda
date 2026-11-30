package io.github.chuck852.linksonda.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeRunStore
import io.github.chuck852.linksonda.domain.CompositeUnmeasured
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.ProfileId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Entity(tableName = "composite_runs", indices = [Index(value = ["profile_id", "started_at"])])
internal data class CompositeRunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "profile_id") val profileId: String,
    val origin: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    val state: String,
    val record: String,
)

@Dao
internal interface CompositeRunDao {
    @Query(
        "SELECT * FROM composite_runs WHERE origin = :origin AND (:profileId IS NULL OR profile_id = :profileId) " +
            "ORDER BY started_at DESC, rowid DESC LIMIT :limit",
    )
    suspend fun recent(origin: String, profileId: String?, limit: Int): List<CompositeRunEntity>

    @Query("SELECT * FROM composite_runs WHERE state = 'RUNNING'")
    suspend fun running(): List<CompositeRunEntity>

    @Upsert
    suspend fun upsert(value: CompositeRunEntity)

    @Query("DELETE FROM composite_runs WHERE started_at < :cutoff AND state != 'RUNNING'")
    suspend fun deleteOlderThan(cutoff: Long)

    @Query("DELETE FROM composite_runs WHERE state != 'RUNNING'")
    suspend fun deleteFinished()
}

/**
 * Report headers survive a run with zero observations. The facts remain in the result table and
 * are joined by the original session, so reopening a report cannot pick up unrelated measurements.
 */
internal class RoomCompositeRunRepository(private val database: LinkSondaDatabase) : CompositeRunStore {
    private val runs = database.compositeRunDao()
    private val recoveryLock = Mutex()
    private var recovered = false

    override suspend fun save(record: CompositeRunRecord) {
        recoverInterruptedRuns()
        runs.upsert(record.toEntity())
    }

    fun observeRecent(profileId: ProfileId? = null): Flow<List<CompositeRun>> =
        database.invalidationTracker.createFlow("composite_runs", "probe_results").map {
            recoverInterruptedRuns()
            database.withTransaction {
                val records = runs.recent(MeasurementOrigin.ANDROID.name, profileId?.value, RECENT_LIMIT)
                    .map { storageJson.decodeFromString<CompositeRunRecord>(it.record) }
                val results = database.probeResultDao().readForSessions(records.map { it.session.id })
                    .groupBy { it.diagnosticSessionId }
                records.map { record ->
                    val facts = results[record.session.id].orEmpty().map { it.result }
                        .filter { it.diagnosticSession == record.session }
                    CompositeRun(record, facts)
                }
            }
        }.distinctUntilChanged()

    private suspend fun recoverInterruptedRuns() = recoveryLock.withLock {
        if (!recovered) {
            database.withTransaction {
                runs.running().forEach { saved ->
                    val record = storageJson.decodeFromString<CompositeRunRecord>(saved.record)
                    val received = database.probeResultDao().readForSessions(listOf(saved.id))
                        .map { it.result }.filter { it.diagnosticSession == record.session }
                        .mapTo(mutableSetOf()) { it.context.probe }
                    val unmeasured = record.unmeasured.associateByTo(linkedMapOf(), CompositeUnmeasured::key)
                    record.plan.components.forEach { component ->
                        if (component.key !in received) {
                            unmeasured.putIfAbsent(
                                component.key, CompositeUnmeasured(component.key, CompositeOmission.EXECUTOR_LOST),
                            )
                        }
                    }
                    runs.upsert(record.copy(
                        state = CompositeRunState.INTERRUPTED,
                        unmeasured = unmeasured.values.toList(),
                    ).toEntity())
                }
            }
            recovered = true
        }
    }

    private fun CompositeRunRecord.toEntity() = CompositeRunEntity(
        id = session.id,
        profileId = session.profileId.value,
        origin = session.point.origin.name,
        startedAt = session.startedAt.toEpochMilli(),
        state = state.name,
        record = storageJson.encodeToString(this),
    )

    private companion object {
        const val RECENT_LIMIT = 30
    }
}
