package io.github.chuck852.linksonda.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRevision
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.ProbeStatusObservation
import io.github.chuck852.linksonda.domain.ProbeStatusReduction
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.reduceProbeStatus
import java.time.Instant
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow

/** One materialized fold per membership. Raw observations stay in probe_results. */
@Entity(tableName = "probe_status", primaryKeys = ["profile_id", "probe_id"])
internal data class ProbeStatusEntity(
    @ColumnInfo(name = "profile_id") val profileId: String,
    @ColumnInfo(name = "probe_id") val probeId: String,
    val revision: Long,
    @ColumnInfo(name = "status_epoch") val epoch: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "network_id") val networkId: String,
    val confirmed: String,
    @ColumnInfo(name = "evidence_at") val evidenceAt: String?,
    val failures: Int,
    val successes: Int,
    val sequence: Long,
    @ColumnInfo(name = "completed_id") val completedId: Long?,
    @ColumnInfo(name = "skipped_id") val skippedId: Long?,
)

internal data class ProbeStatusRow(
    @Embedded val checkpoint: ProbeStatusEntity,
    @ColumnInfo(name = "last_completed") val completed: ProbeResult?,
    @ColumnInfo(name = "last_skipped") val skipped: ProbeResult?,
) {
    fun restore(): ProbeStatusReduction {
        val probe = ProbeKey(ProbeId(checkpoint.probeId), ProbeRevision(checkpoint.revision))
        val context = ProbeContext(probe, NetworkId(checkpoint.networkId))
        val lastCompleted = completed as? ProbeResult.Completed
        val lastSkipped = skipped as? ProbeResult.Skipped
        val confirmed = if (lastCompleted == null) ProbeStatus.UNKNOWN else ProbeStatus.valueOf(checkpoint.confirmed)
        val failures = if (lastCompleted == null) 0 else checkpoint.failures
        return ProbeStatusReduction(
            state = ProbeState(
                context = context,
                status = if (failures > 0) ProbeStatus.PENDING else confirmed,
                lifecycle = ProbeLifecycle.IDLE,
                freshness = if (lastCompleted == null) ProbeFreshness.MISSING else ProbeFreshness.FRESH,
                lastCompleted = lastCompleted,
                lastSkipped = lastSkipped,
            ),
            confirmedStatus = confirmed,
            evidenceFreshness = ProbeFreshness.MISSING, // the projection evaluates age at its supplied clock
            recovery = null,
            lastSequence = checkpoint.sequence,
            lastEvidenceAt = checkpoint.evidenceAt?.takeIf { lastCompleted != null }?.let(Instant::parse),
            failures = failures,
            successes = if (lastCompleted == null) 0 else checkpoint.successes,
        )
    }
}

private const val STATUS_ROWS = "SELECT s.*, c.result AS last_completed, k.result AS last_skipped " +
    "FROM probe_status s JOIN profile_probes p ON p.profile_id = s.profile_id AND p.probe_id = s.probe_id " +
    "AND p.revision = s.revision AND p.status_epoch = s.status_epoch AND p.enabled = 1 " +
    "LEFT JOIN probe_results c ON c.id = s.completed_id LEFT JOIN probe_results k ON k.id = s.skipped_id "

@Dao
internal interface ProbeStatusDao {
    @Query(STATUS_ROWS + "WHERE s.profile_id = :profileId AND s.session_id = :sessionId AND s.network_id = :networkId")
    fun observe(profileId: String, sessionId: String, networkId: String): Flow<List<ProbeStatusRow>>

    @Query(STATUS_ROWS + "WHERE s.profile_id = :profileId AND s.probe_id = :probeId")
    suspend fun find(profileId: String, probeId: String): ProbeStatusRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(status: ProbeStatusEntity)

    @Query(
        "DELETE FROM probe_status WHERE profile_id = :profileId AND NOT EXISTS (" +
            "SELECT 1 FROM profile_probes p WHERE p.profile_id = probe_status.profile_id " +
            "AND p.probe_id = probe_status.probe_id AND p.status_epoch = probe_status.status_epoch " +
            "AND p.revision = probe_status.revision AND p.enabled = 1)",
    )
    suspend fun deleteInvalid(profileId: String)

    @Query(
        "DELETE FROM probe_status WHERE NOT EXISTS (SELECT 1 FROM probe_results WHERE id = completed_id) " +
            "AND NOT EXISTS (SELECT 1 FROM probe_results WHERE id = skipped_id)",
    )
    suspend fun deleteEmpty()

    @Query("DELETE FROM probe_status")
    suspend fun deleteAll()
}

/** Snapshot comes from one Room emission for one profile and live network session. */
class ProfileStatusHistory internal constructor(
    val profileId: ProfileId,
    val sessionId: String,
    val networkId: NetworkId,
    internal val reductions: Map<ProbeKey, ProbeStatusReduction>,
    private val epochs: Map<ProbeKey, String> = emptyMap(),
) {
    // Profiles and status rows have independent Flow collectors. Both must agree on an epoch.
    internal fun forProfile(profile: StoredProfile): ProfileStatusHistory? {
        if (profileId != profile.definition.id) return null
        val active = reductions.filterKeys { key ->
            profile.statusEpochs[key]?.let { it == epochs[key] } == true
        }
        return if (active.size == reductions.size) this else
            ProfileStatusHistory(profileId, sessionId, networkId, active, epochs)
    }
}

internal data class ProbeStatusRun(
    val profileId: ProfileId,
    val key: ProbeKey,
    val epoch: String,
    val thresholds: AlertThresholds,
    val freshFor: Duration,
)

internal fun foldProbeStatusRow(
    previous: ProbeStatusRow?,
    run: ProbeStatusRun,
    sessionId: String,
    sequence: Long,
    result: ProbeResult,
): ProbeStatusEntity {
    val fromScope = previous?.takeIf {
        it.checkpoint.sessionId == sessionId && it.checkpoint.epoch == run.epoch &&
            it.checkpoint.networkId == result.context.networkId?.value && it.checkpoint.revision == run.key.revision.value
    }
    val restored = fromScope?.restore()
    // Advance the fold using event time. Regressed timestamps are consumed by ID, without
    // changing the last raw observation or the series. Equal timestamps keep the ID order.
    val eventTime = maxOf(result.recordedAt, restored?.state?.lastCompleted?.recordedAt ?: result.recordedAt,
        restored?.state?.lastSkipped?.recordedAt ?: result.recordedAt)
    val reduced = reduceProbeStatus(
        previous = restored,
        context = result.context,
        thresholds = run.thresholds,
        now = eventTime,
        freshFor = run.freshFor,
        observation = ProbeStatusObservation(sequence, result),
    )
    return ProbeStatusEntity(
        profileId = run.profileId.value,
        probeId = run.key.id.value,
        revision = run.key.revision.value,
        epoch = run.epoch,
        sessionId = sessionId,
        networkId = requireNotNull(result.context.networkId).value,
        confirmed = reduced.confirmedStatus.name,
        evidenceAt = reduced.lastEvidenceAt?.toString(),
        failures = reduced.failures,
        successes = reduced.successes,
        sequence = reduced.lastSequence,
        completedId = if (reduced.state.lastCompleted === result) sequence else fromScope?.checkpoint?.completedId,
        skippedId = if (reduced.state.lastSkipped === result) sequence else fromScope?.checkpoint?.skippedId,
    )
}
