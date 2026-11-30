package io.github.chuck852.linksonda.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProbeConfigDao {
    @Query("SELECT * FROM probe_configs WHERE probe_id = :probeId ORDER BY revision DESC LIMIT 1")
    suspend fun latest(probeId: String): ProbeConfigEntity?

    @Query("SELECT * FROM probe_configs WHERE probe_id = :probeId AND revision = :revision")
    suspend fun find(probeId: String, revision: Long): ProbeConfigEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(config: ProbeConfigEntity)

    @Query("UPDATE probe_configs SET name = :name WHERE probe_id = :probeId AND revision = :revision")
    suspend fun updateName(probeId: String, revision: Long, name: String)
}

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profiles ORDER BY name COLLATE NOCASE, profile_id")
    suspend fun getProfiles(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE profile_id = :profileId")
    suspend fun find(profileId: String): ProfileEntity?

    @Query("SELECT * FROM profile_probes WHERE profile_id = :profileId ORDER BY position")
    suspend fun probes(profileId: String): List<ProfileProbeEntity>

    @Query("SELECT enabled FROM profile_probes WHERE profile_id = :profileId AND probe_id = :probeId")
    suspend fun probeEnabled(profileId: String, probeId: String): Boolean?

    @Query("SELECT * FROM profile_probes WHERE profile_id = :profileId AND probe_id = :probeId")
    suspend fun probe(profileId: String, probeId: String): ProfileProbeEntity?

    @Query(
        "UPDATE profile_probes SET status_epoch = CASE WHEN enabled != :enabled THEN :epoch ELSE status_epoch END, " +
            "enabled = :enabled WHERE profile_id = :profileId AND probe_id = :probeId",
    )
    suspend fun setProbeEnabled(profileId: String, probeId: String, enabled: Boolean, epoch: String): Int

    @Query("SELECT * FROM probe_groups WHERE profile_id = :profileId ORDER BY position")
    suspend fun groups(profileId: String): List<ProbeGroupEntity>

    @Query("SELECT * FROM probe_group_members WHERE profile_id = :profileId AND group_name = :groupName")
    suspend fun groupMembers(profileId: String, groupName: String): List<ProbeGroupMemberEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: ProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProbes(probes: List<ProfileProbeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGroups(groups: List<ProbeGroupEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGroupMembers(members: List<ProbeGroupMemberEntity>)

    @Query("DELETE FROM probe_group_members WHERE profile_id = :profileId")
    suspend fun deleteGroupMembers(profileId: String)

    @Query("DELETE FROM probe_groups WHERE profile_id = :profileId")
    suspend fun deleteGroups(profileId: String)

    @Query("DELETE FROM profile_probes WHERE profile_id = :profileId")
    suspend fun deleteProbes(profileId: String)

    @Query("DELETE FROM profiles WHERE profile_id = :profileId")
    suspend fun deleteProfile(profileId: String)
}

@Dao
interface NetworkSnapshotDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(snapshot: NetworkSnapshotEntity)

    @Query("SELECT COUNT(*) FROM network_snapshots")
    suspend fun count(): Int

    @Query(
        "DELETE FROM network_snapshots WHERE captured_at < :cutoff " +
            "AND network_id NOT IN (SELECT network_id FROM probe_results WHERE network_id IS NOT NULL) " +
            "AND network_id NOT IN (SELECT network_id FROM incidents)",
    )
    suspend fun deleteUnreferencedBefore(cutoff: Long): Int

    @Query(
        "DELETE FROM network_snapshots " +
            "WHERE network_id NOT IN (SELECT network_id FROM probe_results WHERE network_id IS NOT NULL) " +
            "AND network_id NOT IN (SELECT network_id FROM incidents)",
    )
    suspend fun deleteAllUnreferenced(): Int
}

private const val AND_LOCAL_HISTORY =
    "AND (measurement_origin IS NULL OR (measurement_origin = 'ANDROID' " +
        "AND (:pointId IS NULL OR measurement_point_id = :pointId))) "

@Dao
interface ProbeResultDao {
    @Query(
        "SELECT * FROM probe_results WHERE probe_id = :probeId AND revision = :revision " + AND_LOCAL_HISTORY +
            "AND network_id IS :networkId ORDER BY recorded_at DESC, id DESC",
    )
    fun observe(
        probeId: String,
        revision: Long,
        networkId: String?,
        pointId: String? = null,
    ): Flow<List<ProbeResultEntity>>

    @Query(
        "SELECT * FROM probe_results WHERE probe_id = :probeId AND revision = :revision " + AND_LOCAL_HISTORY +
            "AND network_id IS :networkId ORDER BY recorded_at DESC, id DESC LIMIT :limit",
    )
    fun observeLimited(
        probeId: String,
        revision: Long,
        networkId: String?,
        limit: Int,
        pointId: String? = null,
    ): Flow<List<ProbeResultEntity>>

    @Query(
        "SELECT * FROM probe_results WHERE probe_id = :probeId AND revision = :revision " + AND_LOCAL_HISTORY +
            "AND network_id IS :networkId AND result LIKE '%\"type\":\"completed\"%' " +
            "ORDER BY recorded_at DESC, id DESC LIMIT 1",
    )
    fun observeLatestCompleted(
        probeId: String,
        revision: Long,
        networkId: String?,
        pointId: String? = null,
    ): Flow<ProbeResultEntity?>

    @Query(
        "SELECT * FROM probe_results WHERE probe_id = :probeId AND revision = :revision " + AND_LOCAL_HISTORY +
            "AND network_id IS :networkId AND result LIKE '%\"type\":\"skipped\"%' " +
            "ORDER BY recorded_at DESC, id DESC LIMIT 1",
    )
    fun observeLatestSkipped(
        probeId: String,
        revision: Long,
        networkId: String?,
        pointId: String? = null,
    ): Flow<ProbeResultEntity?>

    @Query(
        "SELECT * FROM probe_results WHERE probe_id = :probeId AND revision = :revision " + AND_LOCAL_HISTORY +
            "AND network_id IS NULL AND result LIKE '%\"type\":\"skipped\"%' " +
            "AND (result LIKE '%\"reason\":\"UNSUPPORTED\"%' " +
            "OR result LIKE '%\"reason\":\"NO_NETWORK\"%') " +
            "ORDER BY recorded_at DESC, id DESC LIMIT 1",
    )
    fun observeLatestNetworklessSkip(
        probeId: String,
        revision: Long,
        pointId: String? = null,
    ): Flow<ProbeResultEntity?>

    @Query(
        "SELECT * FROM probe_results WHERE diagnostic_session_id = :sessionId " +
            "AND measurement_origin = :origin AND measurement_point_id = :pointId " +
            "ORDER BY recorded_at, id",
    )
    fun observeDiagnosticSession(sessionId: String, origin: String, pointId: String): Flow<List<ProbeResultEntity>>

    @Query("SELECT * FROM probe_results WHERE diagnostic_session_id IN (:sessionIds) ORDER BY recorded_at, id")
    suspend fun readForSessions(sessionIds: List<String>): List<ProbeResultEntity>

    @Insert
    suspend fun insert(result: ProbeResultEntity): Long

    @Query("DELETE FROM probe_results WHERE recorded_at < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int

    @Query("DELETE FROM probe_results")
    suspend fun deleteAll(): Int

    @Query(
        "DELETE FROM probe_results WHERE diagnostic_session_id IS NULL OR diagnostic_session_id NOT IN " +
            "(SELECT id FROM composite_runs WHERE state = 'RUNNING')",
    )
    suspend fun deleteHistory(): Int
}

@Dao
interface IncidentDao {
    @Query(
        "SELECT * FROM incidents WHERE profile_id = :profileId AND network_id = :networkId " +
            "ORDER BY opened_at DESC",
    )
    fun observe(profileId: String, networkId: String): Flow<List<IncidentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(incident: IncidentEntity)

    @Query("DELETE FROM incidents WHERE recovered_at IS NOT NULL AND recovered_at < :cutoff")
    suspend fun deleteRecoveredOlderThan(cutoff: Long): Int

    @Query("DELETE FROM incidents WHERE recovered_at IS NOT NULL")
    suspend fun deleteRecovered(): Int
}
