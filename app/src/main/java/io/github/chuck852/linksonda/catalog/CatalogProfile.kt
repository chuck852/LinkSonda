package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeGroup
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProfileDefaults
import io.github.chuck852.linksonda.domain.ProfileId

/**
 * Materializes a runnable catalog preset as a normal editable profile. It uses fresh IDs and
 * never writes to DataStore or starts a check; the caller decides whether to save it.
 */
fun catalogTargetToProfile(target: CatalogTarget, profileId: ProfileId): MonitoringProfile {
    require(target.exposed) { "Only exposed manual presets can be copied" }
    val source = requireNotNull(target.config) { "Runnable preset has no typed probe" }
    val probe = ProbeConfig(
        id = ProbeId("${profileId.value}:${target.catalogId}"),
        name = target.name,
        request = source.request,
        timeout = source.timeout,
    )
    val interval = maxOf(
        target.limits.minimumInterval ?: ProfileDefaults.interval,
        ProfileDefaults.interval,
    )
    return MonitoringProfile(
        id = profileId,
        name = target.name,
        preset = Preset(
            id = "${profileId.value}:preset",
            name = target.name,
            probes = listOf(probe),
        ),
        groups = listOf(ProbeGroup(target.name, setOf(probe.id))),
        schedule = MonitoringSchedule(interval = interval, maxConcurrentProbes = 1),
        thresholds = AlertThresholds(
            consecutiveFailures = ProfileDefaults.CONSECUTIVE_FAILURES,
            consecutiveSuccesses = ProfileDefaults.CONSECUTIVE_SUCCESSES,
        ),
        notifications = NotificationSettings(enabled = false),
    )
}
