package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeServiceDependency
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.ProfileTemplateLink
import io.github.chuck852.linksonda.domain.addOrReplaceProbe
import io.github.chuck852.linksonda.domain.newMonitoringProfile
import kotlin.time.Duration.Companion.seconds

data class CompositeTemplateComponent(
    val id: String,
    val group: String,
    val coverageKey: String,
    val config: ProbeConfig,
    val networkControl: Boolean,
    val extended: Boolean = false,
) {
    internal fun instantiate(probeId: ProbeId) = ProbeConfig(probeId, config.name, config.request, config.timeout)
}

data class CompositeTemplateUpdate(
    val previousVersion: Int,
    val nextVersion: Int,
    val added: List<String>,
    val retired: List<String>,
    val different: List<String>,
)

data class CompositeProfileTemplate(
    val id: String,
    val version: Int,
    val components: List<CompositeTemplateComponent>,
    val unavailableGroups: List<String>,
) {
    init {
        require(id.isNotBlank() && version > 0)
        require(components.map { it.id }.distinct().size == components.size)
    }

    fun materialize(profileId: ProfileId, name: String): MonitoringProfile {
        val profile = newMonitoringProfile(profileId, name).let {
            it.copy(preset = it.preset.copy(name = name), schedule = MonitoringSchedule(300.seconds, 1))
        }
        return addComponents(profile, components, disabled = false)
    }

    /** Updates are explicit and leave effective definitions and removed components under user control. */
    fun update(profile: MonitoringProfile): MonitoringProfile {
        if (previewUpdate(profile) == null) return profile
        val known = checkNotNull(profile.template).components
        return addComponents(profile, components.filterNot { it.id in known }, disabled = true)
    }

    fun previewUpdate(profile: MonitoringProfile): CompositeTemplateUpdate? {
        val link = profile.template?.takeIf { it.id == id && it.version < version } ?: return null
        val current = profile.preset.probes.associateBy(ProbeConfig::id)
        val expected = components.mapTo(mutableSetOf(), CompositeTemplateComponent::id)
        return CompositeTemplateUpdate(
            previousVersion = link.version,
            nextVersion = version,
            added = components.filterNot { it.id in link.components }.map { it.config.name },
            retired = (link.components.keys - expected).mapNotNull { current[link.components.getValue(it)]?.name },
            different = components.mapNotNull { component ->
                val probeId = link.components[component.id] ?: return@mapNotNull null
                val probe = current[probeId] ?: return@mapNotNull null
                val differentDefinition = probe.request != component.config.request ||
                    probe.timeout != component.config.timeout ||
                    probe.name != component.config.name ||
                    profile.groups.none { it.name == component.group && probe.id in it.probeIds } ||
                    (probe.id in profile.networkControlProbeIds) != component.networkControl ||
                    (probe.id in profile.extendedProbeIds) != component.extended
                probe.name.takeIf { differentDefinition }
            },
        )
    }

    private fun addComponents(
        profile: MonitoringProfile,
        additions: List<CompositeTemplateComponent>,
        disabled: Boolean,
    ): MonitoringProfile {
        val ids = profile.template?.components.orEmpty().toMutableMap()
        val occupied = (ids.values + profile.preset.probes.map(ProbeConfig::id)).toMutableSet()
        val updated = additions.fold(profile) { current, component ->
            val baseId = "${profile.id.value}:template:${component.id}"
            var probeId = ProbeId(baseId)
            var suffix = 2
            while (!occupied.add(probeId)) probeId = ProbeId("$baseId-${suffix++}")
            ids[component.id] = probeId
            val withProbe = current.addOrReplaceProbe(component.instantiate(probeId), component.group, component.networkControl)
            withProbe.copy(
                disabledProbeIds = if (disabled) withProbe.disabledProbeIds + probeId else withProbe.disabledProbeIds,
                extendedProbeIds = if (component.extended) withProbe.extendedProbeIds + probeId else withProbe.extendedProbeIds,
            )
        }
        return updated.copy(template = ProfileTemplateLink(id, version, ids.toMap()))
    }
}

private const val RUSSIA_TEMPLATE_ID = "russia-network"
private const val RUSSIA_TEMPLATE_VERSION = 1

private fun catalogComponent(id: String, group: String, coverage: String, extended: Boolean = false): CompositeTemplateComponent {
    val target = requireNotNull(BuiltInCatalogExecutionSource.target(id)).also { require(it.exposed) }
    val config = requireNotNull(target.config).update(name = target.name)
    return CompositeTemplateComponent(id, group, coverage, config, networkControl = true, extended = extended)
}

private val russiaTemplate by lazy {
    CompositeProfileTemplate(
        id = RUSSIA_TEMPLATE_ID,
        version = RUSSIA_TEMPLATE_VERSION,
        components = listOf(
            CompositeTemplateComponent(
                id = "android-system-dns",
                group = "DNS (Android)",
                coverageKey = "system-dns",
                config = ProbeConfig(
                    id = ProbeId("template:android-system-dns"),
                    name = "DNS (Android)",
                    request = ProbeRequest.SystemDns(DnsQuestion("example.com", 1), DnsExpectation(0, true)),
                    timeout = 5.seconds,
                ),
                networkControl = true,
            ),
            catalogComponent("selectel-speedtest-tls", "Selectel", "ru-hosting-tls"),
            catalogComponent("github-zen-https", "GitHub", "external-https"),
            catalogComponent("yandex-dns-udp", "Yandex DNS", "independent-dns", extended = true),
        ),
        unavailableGroups = listOf("ru-public-web", "ru-operator-web"),
    )
}

fun russiaNetworkTemplate(): CompositeProfileTemplate = russiaTemplate

/** Coverage is a property of the enabled configuration, not an assertion that a direction responded. */
fun compositeMissingGroups(profile: MonitoringProfile, mode: CompositeRunMode = CompositeRunMode.EXTENDED): List<String> {
    val template = russiaNetworkTemplate()
    if (profile.template?.id != template.id) return emptyList()
    val controls = profile.preset.probes.asSequence()
        .filter { it.id in profile.networkControlProbeIds && it.id !in profile.disabledProbeIds }
        .filter { mode == CompositeRunMode.EXTENDED || it.id !in profile.extendedProbeIds }
        .map(ProbeConfig::request)
        .toSet()
    val missing = template.components
        .filter { mode == CompositeRunMode.EXTENDED || !it.extended }
        .filterNot { it.config.request in controls }
        .map(CompositeTemplateComponent::coverageKey)
    return template.unavailableGroups + missing
}

/** Only the documented public operation participates, even if the check has been renamed or copied. */
fun compositeServiceDependencies(profile: MonitoringProfile): List<CompositeServiceDependency> {
    val documentedRequest = requireNotNull(
        BuiltInCatalogExecutionSource.target("github-zen-https")?.config,
    ).request
    val probe = profile.preset.probes.singleOrNull { candidate ->
        candidate.id !in profile.disabledProbeIds && candidate.request == documentedRequest
    } ?: return emptyList()
    return listOf(
        CompositeServiceDependency(
            service = "GitHub REST API · Zen",
            sourceUrl = "https://docs.github.com/en/rest/meta/meta#get-the-zen-of-github",
            alternatives = listOf(setOf(probe.key)),
        ),
    )
}
