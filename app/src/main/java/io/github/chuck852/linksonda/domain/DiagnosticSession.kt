package io.github.chuck852.linksonda.domain

import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable

enum class MeasurementOrigin { ANDROID, SSH_HOST }

@Serializable
data class MeasurementPoint(val origin: MeasurementOrigin, val id: String) {
    init { require(id.isNotBlank()) }
}

/** One execution window. The Android network identity and snapshot are captured at its boundary. */
@Serializable
data class DiagnosticSession(
    val id: String,
    @Contextual val startedAt: Instant,
    val point: MeasurementPoint,
    val profileId: ProfileId,
    val profileVersion: String,
    val catalogVersion: String,
    val network: NetworkSnapshot?,
    val networkSessionId: String?,
    val mode: ProbeMode? = null,
    val interpretationVersion: String? = null,
) {
    init {
        require(id.isNotBlank() && profileVersion.isNotBlank() && catalogVersion.isNotBlank())
        require(networkSessionId == null || network != null)
    }
}

/** A stable revision of the effective profile. Individual request semantics are keyed by probe revision. */
internal fun MonitoringProfile.diagnosticVersion(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(bytes)
    }

    add("profile-v3")
    add(id.value)
    add(name)
    add(preset.id)
    add(preset.name)
    add(template?.id.orEmpty())
    add(template?.version?.toString().orEmpty())
    add(preset.probes.size.toString())
    preset.probes.forEach { probe ->
        add(probe.id.value)
        add(probe.revision.value.toString())
        add(probe.name)
        add((probe.id !in disabledProbeIds).toString())
        add((probe.id in networkControlProbeIds).toString())
        add((probe.id in extendedProbeIds).toString())
    }
    add(groups.size.toString())
    groups.forEach { group ->
        add(group.name)
        add(group.probeIds.size.toString())
        group.probeIds.map { it.value }.sorted().forEach(::add)
    }
    add(schedule.interval.inWholeMilliseconds.toString())
    add(schedule.maxConcurrentProbes.toString())
    add(thresholds.consecutiveFailures.toString())
    add(thresholds.consecutiveSuccesses.toString())
    add(notifications.enabled.toString())
    add(notifications.repeatInterval?.inWholeMilliseconds?.toString().orEmpty())
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
