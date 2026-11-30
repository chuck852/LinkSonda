package io.github.chuck852.linksonda.storage

import androidx.room.withTransaction
import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.Incident
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeGroup
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeRevision
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ProfileRepository
import io.github.chuck852.linksonda.domain.ProfileTemplateLink
import io.github.chuck852.linksonda.domain.ResultRepository
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class StaleProbeRevisionException(probeId: ProbeId, revision: ProbeRevision) :
    IllegalStateException("Probe ${probeId.value} revision ${revision.value} is older than stored history")

class ConflictingProbeRevisionException(probeId: ProbeId, revision: ProbeRevision) :
    IllegalStateException("Probe ${probeId.value} revision ${revision.value} has different execution parameters")

internal data class StoredProfile(
    val definition: MonitoringProfile,
    val statusEpochs: Map<ProbeKey, String>,
)

class RoomProfileRepository(
    private val database: LinkSondaDatabase,
    private val clock: Clock = Clock.systemUTC(),
) : ProfileRepository {
    private val profileDao = database.profileDao()
    private val configDao = database.probeConfigDao()

    override fun observeProfiles(): Flow<List<MonitoringProfile>> =
        observeStoredProfiles().map { profiles -> profiles.map { it.definition } }

    internal fun observeStoredProfiles(): Flow<List<StoredProfile>> =
        database.invalidationTracker.createFlow("profiles", "profile_probes").map {
            database.withTransaction {
                profileDao.getProfiles().map { profile -> loadProfile(profile) }
            }
        }.distinctUntilChanged()

    suspend fun probeEnabled(profileId: ProfileId, probeId: ProbeId): Boolean? =
        profileDao.probeEnabled(profileId.value, probeId.value)

    internal suspend fun readProfile(profileId: ProfileId): MonitoringProfile? =
        database.withTransaction { profileDao.find(profileId.value)?.let { loadProfile(it).definition } }

    suspend fun setProbeEnabled(profileId: ProfileId, probeId: ProbeId, enabled: Boolean): Boolean =
        database.withTransaction {
            val updated = profileDao.setProbeEnabled(profileId.value, probeId.value, enabled, UUID.randomUUID().toString())
            database.probeStatusDao().deleteInvalid(profileId.value)
            updated > 0
        }

    override suspend fun saveProfile(profile: MonitoringProfile) {
        database.withTransaction {
            profile.preset.probes.forEach { saveConfig(it) }
            // A dedicated toggle can commit before a profile edit made from an older snapshot.
            val existing = profileDao.probes(profile.id.value).associateBy { it.probeId }
            val old = profileDao.find(profile.id.value)
            val samePolicy = old?.intervalMillis == profile.schedule.interval.inWholeMilliseconds &&
                old.consecutiveFailures == profile.thresholds.consecutiveFailures &&
                old.consecutiveSuccesses == profile.thresholds.consecutiveSuccesses
            profileDao.deleteGroupMembers(profile.id.value)
            profileDao.deleteGroups(profile.id.value)
            profileDao.deleteProbes(profile.id.value)
            profileDao.upsert(profile.toEntity())
            profileDao.insertProbes(
                profile.preset.probes.mapIndexed { position, config ->
                    ProfileProbeEntity(
                        profileId = profile.id.value,
                        probeId = config.id.value,
                        revision = config.revision.value,
                        position = position,
                        networkControl = config.id in profile.networkControlProbeIds,
                        extended = config.id in profile.extendedProbeIds,
                        enabled = existing[config.id.value]?.enabled ?: (config.id !in profile.disabledProbeIds),
                        statusEpoch = existing[config.id.value]
                            ?.takeIf { samePolicy && it.revision == config.revision.value }?.statusEpoch
                            ?: UUID.randomUUID().toString(),
                    )
                },
            )
            profileDao.insertGroups(
                profile.groups.mapIndexed { position, group ->
                    ProbeGroupEntity(profile.id.value, group.name, position)
                },
            )
            profile.groups.forEach { group ->
                profileDao.insertGroupMembers(
                    group.probeIds.map { probeId ->
                        ProbeGroupMemberEntity(profile.id.value, group.name, probeId.value)
                    },
                )
            }
            database.probeStatusDao().deleteInvalid(profile.id.value)
        }
    }

    override suspend fun deleteProfile(profileId: ProfileId) {
        database.withTransaction {
            profileDao.deleteGroupMembers(profileId.value)
            profileDao.deleteGroups(profileId.value)
            profileDao.deleteProbes(profileId.value)
            profileDao.deleteProfile(profileId.value)
            database.probeStatusDao().deleteInvalid(profileId.value)
        }
    }

    private suspend fun saveConfig(config: ProbeConfig) {
        val latest = configDao.latest(config.id.value)
        if (latest == null) {
            configDao.insert(config.toEntity())
            return
        }
        if (config.revision.value < latest.revision) {
            throw StaleProbeRevisionException(config.id, config.revision)
        }
        if (config.revision.value > latest.revision) {
            configDao.insert(config.toEntity())
            return
        }
        if (latest.request != config.request || latest.timeoutMillis != config.timeout.inWholeMilliseconds) {
            throw ConflictingProbeRevisionException(config.id, config.revision)
        }
        if (latest.name != config.name) {
            configDao.updateName(config.id.value, config.revision.value, config.name)
        }
    }

    private suspend fun loadProfile(entity: ProfileEntity): StoredProfile {
        val links = profileDao.probes(entity.profileId)
        val probes = links.map { link ->
            val config = checkNotNull(configDao.find(link.probeId, link.revision)) {
                "Missing probe configuration ${link.probeId} @ ${link.revision}"
            }
            config.toDomain()
        }
        val groups = profileDao.groups(entity.profileId).map { group ->
            ProbeGroup(
                name = group.name,
                probeIds = profileDao.groupMembers(entity.profileId, group.name)
                    .map { ProbeId(it.probeId) }
                    .toSet(),
            )
        }
        val definition = MonitoringProfile(
            id = ProfileId(entity.profileId),
            name = entity.name,
            preset = Preset(entity.presetId, entity.presetName, probes),
            groups = groups,
            schedule = MonitoringSchedule(
                interval = entity.intervalMillis.milliseconds,
                maxConcurrentProbes = entity.maxConcurrentProbes,
            ),
            thresholds = AlertThresholds(
                consecutiveFailures = entity.consecutiveFailures,
                consecutiveSuccesses = entity.consecutiveSuccesses,
            ),
            notifications = NotificationSettings(
                enabled = entity.notificationsEnabled,
                repeatInterval = entity.repeatIntervalMillis?.milliseconds,
            ),
            disabledProbeIds = links.filterNot { it.enabled }.mapTo(linkedSetOf()) { ProbeId(it.probeId) },
            networkControlProbeIds = links.filter { it.networkControl }.mapTo(linkedSetOf()) { ProbeId(it.probeId) },
            template = entity.templateLink?.let { storageJson.decodeFromString<ProfileTemplateLink>(it) },
            extendedProbeIds = links.filter { it.extended }.mapTo(linkedSetOf()) { ProbeId(it.probeId) },
        )
        return StoredProfile(
            definition,
            links.associate { ProbeKey(ProbeId(it.probeId), ProbeRevision(it.revision)) to it.statusEpoch },
        )
    }

    private fun ProbeConfig.toEntity() = ProbeConfigEntity(
        probeId = id.value,
        revision = revision.value,
        name = name,
        request = request,
        timeoutMillis = timeout.inWholeMilliseconds,
    )

    private fun ProbeConfigEntity.toDomain(): ProbeConfig = ProbeConfig.restore(
        key = ProbeKey(ProbeId(probeId), ProbeRevision(revision)),
        name = name,
        request = request,
        timeout = timeoutMillis.milliseconds,
    )

    private fun MonitoringProfile.toEntity() = ProfileEntity(
        profileId = id.value,
        name = name,
        presetId = preset.id,
        presetName = preset.name,
        intervalMillis = schedule.interval.inWholeMilliseconds,
        maxConcurrentProbes = schedule.maxConcurrentProbes,
        consecutiveFailures = thresholds.consecutiveFailures,
        consecutiveSuccesses = thresholds.consecutiveSuccesses,
        notificationsEnabled = notifications.enabled,
        repeatIntervalMillis = notifications.repeatInterval?.inWholeMilliseconds,
        savedAt = clock.millis(),
        templateLink = template?.let { storageJson.encodeToString(it) },
    )
}

class RoomResultRepository(
    private val database: LinkSondaDatabase,
    private val localPoint: MeasurementPoint? = null,
) : ResultRepository {
    private val resultDao = database.probeResultDao()
    private val incidentDao = database.incidentDao()
    private val networkDao = database.networkSnapshotDao()

    override fun observeResults(context: ProbeContext): Flow<List<ProbeResult>> =
        resultDao.observe(
            probeId = context.probe.id.value,
            revision = context.probe.revision.value,
            networkId = context.networkId?.value,
            pointId = localPoint?.id,
        ).map { rows -> rows.map { it.result } }

    fun observeDiagnosticSession(sessionId: String, point: MeasurementPoint): Flow<List<ProbeResult>> =
        resultDao.observeDiagnosticSession(sessionId, point.origin.name, point.id)
            .map { rows -> rows.map { it.result } }

    override fun observeIncidents(profileId: ProfileId, networkId: NetworkId): Flow<List<Incident>> =
        incidentDao.observe(profileId.value, networkId.value).map { rows -> rows.map { it.incident } }

    internal suspend fun statusRun(profileId: ProfileId, key: ProbeKey): ProbeStatusRun? =
        database.withTransaction {
            val profile = database.profileDao().find(profileId.value) ?: return@withTransaction null
            val link = database.profileDao().probe(profileId.value, key.id.value)
                ?.takeIf { it.enabled && it.revision == key.revision.value } ?: return@withTransaction null
            ProbeStatusRun(
                profileId, key, link.statusEpoch,
                AlertThresholds(profile.consecutiveFailures, profile.consecutiveSuccesses),
                profile.intervalMillis.milliseconds * 2,
            )
        }

    internal fun observeStatus(profileId: ProfileId, sessionId: String, networkId: NetworkId): Flow<ProfileStatusHistory> =
        database.probeStatusDao().observe(profileId.value, sessionId, networkId.value).map { rows ->
            val restored = rows.associate { row ->
                val reduction = row.restore()
                reduction.state.context.probe to (reduction to row.checkpoint.epoch)
            }
            ProfileStatusHistory(
                profileId, sessionId, networkId, restored.mapValues { it.value.first }, restored.mapValues { it.value.second },
            )
        }

    override suspend fun saveResult(result: ProbeResult, network: NetworkSnapshot?) =
        saveObservation(result, network, null, null)

    internal suspend fun saveRun(
        outcome: ProbeExecutionOutcome,
        run: ProbeStatusRun,
        mode: ProbeMode? = null,
        activeSession: () -> String?,
    ) {
        val captured = when (val result = outcome.result) {
            is ProbeResult.Completed -> result.copy(networkAtRun = outcome.network, executionMode = mode)
            is ProbeResult.Skipped -> result.copy(networkAtRun = outcome.network, executionMode = mode)
        }
        saveObservation(captured, outcome.network, run, outcome.networkSessionId?.let { sessionId ->
            { sessionId.takeIf { it == activeSession() } }
        })
    }

    private suspend fun saveObservation(
        result: ProbeResult,
        network: NetworkSnapshot?,
        run: ProbeStatusRun?,
        activeSession: (() -> String?)?,
    ) {
        val contextNetwork = result.context.networkId
        val snapshot = if (contextNetwork == null) {
            require(network == null) { "A result without a network must not carry a network snapshot" }
            null
        } else {
            requireNotNull(network) { "A result with a network requires its snapshot" }
            require(network.id == contextNetwork) { "Result and network snapshot must describe the same network" }
            network
        }

        val diagnostic = result.diagnosticSession
        require(diagnostic == null || snapshot == diagnostic.network) {
            "Persisted snapshot must match the diagnostic session boundary"
        }
        val point = diagnostic?.point
        val localResult = point == null ||
            (point.origin == MeasurementOrigin.ANDROID && (localPoint == null || point == localPoint))
        database.withTransaction {
            if (localResult) snapshot?.let { networkDao.upsert(it.toEntity()) }
            val id = resultDao.insert(
                ProbeResultEntity(
                    probeId = result.context.probe.id.value,
                    revision = result.context.probe.revision.value,
                    networkId = contextNetwork?.value,
                    recordedAt = result.recordedAt.toEpochMilli(),
                    result = result,
                    diagnosticSessionId = result.diagnosticSession?.id,
                    measurementOrigin = result.diagnosticSession?.point?.origin?.name,
                    measurementPointId = result.diagnosticSession?.point?.id,
                ),
            )
            val sessionId = activeSession?.invoke()
            val monitoringObservation = diagnostic == null || result.executionMode == ProbeMode.BACKGROUND
            val statusApplicable = localResult && monitoringObservation && result.diagnosticFacts?.interruption == null
            if (statusApplicable && run != null && sessionId != null && contextNetwork != null && result.context.probe == run.key) {
                val link = database.profileDao().probe(run.profileId.value, run.key.id.value)
                if (link?.enabled == true && link.revision == run.key.revision.value && link.statusEpoch == run.epoch) {
                    val statusDao = database.probeStatusDao()
                    val previous = statusDao.find(run.profileId.value, run.key.id.value)
                    statusDao.save(foldProbeStatusRow(previous, run, sessionId, id, result))
                }
            }
        }
    }

    override suspend fun saveIncident(incident: Incident, network: NetworkSnapshot) {
        require(network.id == incident.networkId) { "Incident and network snapshot must describe the same network" }

        database.withTransaction {
            networkDao.upsert(network.toEntity())
            incidentDao.upsert(
                IncidentEntity(
                    id = incident.id,
                    profileId = incident.profileId.value,
                    networkId = incident.networkId.value,
                    openedAt = incident.openedAt.toEpochMilli(),
                    recoveredAt = incident.recoveredAt?.toEpochMilli(),
                    incident = incident,
                ),
            )
        }
    }

    private fun NetworkSnapshot.toEntity() = NetworkSnapshotEntity(
        networkId = id.value,
        capturedAt = capturedAt.toEpochMilli(),
        transports = transports.joinToString(",") { it.name },
        ipFamilies = ipFamilies.joinToString(",") { it.name },
        validation = validation.name,
    )
}

