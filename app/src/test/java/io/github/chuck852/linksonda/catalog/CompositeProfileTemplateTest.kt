package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.copyMonitoringProfile
import io.github.chuck852.linksonda.domain.removeProbe
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeProfileTemplateTest {
    private val template = russiaNetworkTemplate()

    @Test
    fun includesThreeBasicDirectionsAndAnOptionalComparableDnsComponent() {
        val profile = template.materialize(ProfileId("first"), "Russia")
        val probes = profile.preset.probes
        assertEquals(3, probes.count { it.id !in profile.extendedProbeIds })
        assertEquals(4, profile.groups.size)
        assertEquals(probes.map { it.id }.toSet(), profile.networkControlProbeIds)
        assertTrue(profile.disabledProbeIds.isEmpty())
        val question = (probes.single { it.request is ProbeRequest.SystemDns }.request as ProbeRequest.SystemDns).question
        val extra = probes.single { it.id in profile.extendedProbeIds }.request as ProbeRequest.DirectDns
        assertEquals(question, extra.question)
        assertEquals(listOf("ru-public-web", "ru-operator-web"), compositeMissingGroups(profile, CompositeRunMode.BASIC))
        assertEquals(listOf("ru-public-web", "ru-operator-web"), compositeMissingGroups(profile, CompositeRunMode.EXTENDED))
    }

    @Test
    fun changedSemanticsDisableOrRemovalRecalculateCoverageWithoutAffectingTheTemplate() {
        val profile = template.materialize(ProfileId("edited"), "Russia")
        val github = profile.preset.probes.single { it.request is ProbeRequest.Http }
        val changedRequest = (github.request as ProbeRequest.Http).copy(url = URI("https://example.net/"))
        val modified = github.update(request = changedRequest)
        val system = profile.preset.probes.single { it.request is ProbeRequest.SystemDns }
        val extended = profile.extendedProbeIds.single()
        val changed = profile.copy(
            preset = profile.preset.copy(probes = profile.preset.probes.map { if (it.id == github.id) modified else it }),
            disabledProbeIds = setOf(system.id),
        ).removeProbe(extended)
        assertEquals(
            setOf("ru-public-web", "ru-operator-web", "system-dns", "external-https"),
            compositeMissingGroups(changed, CompositeRunMode.BASIC).toSet(),
        )
        assertTrue("independent-dns" in compositeMissingGroups(changed, CompositeRunMode.EXTENDED))
        assertFalse("external-https" in compositeMissingGroups(profile))
    }

    @Test
    fun serviceRelationshipNamesOnlyTheDocumentedEnabledOperation() {
        val profile = template.materialize(ProfileId("service"), "Russia")
        val github = profile.preset.probes.single { it.request is ProbeRequest.Http }
        val dependency = compositeServiceDependencies(profile).single()
        assertEquals("GitHub REST API · Zen", dependency.service)
        assertEquals(listOf(setOf(github.key)), dependency.alternatives)
        assertTrue(dependency.sourceUrl.endsWith("#get-the-zen-of-github"))
        assertTrue(compositeServiceDependencies(profile.copy(disabledProbeIds = setOf(github.id))).isEmpty())

        val changedRequest = (github.request as ProbeRequest.Http).copy(url = URI("https://api.github.com/meta"))
        val edited = profile.copy(
            preset = profile.preset.copy(
                probes = profile.preset.probes.map { if (it.id == github.id) it.update(request = changedRequest) else it },
            ),
        )
        assertTrue(compositeServiceDependencies(edited).isEmpty())
    }

    @Test
    fun explicitUpdatePreservesDefinitionsRolesAndTombstonesAndAddsDisabledMembership() {
        val initial = template.materialize(ProfileId("before"), "Custom name")
        val originalGithub = initial.preset.probes.single { it.request is ProbeRequest.Http }
        val revised = originalGithub.update(
            name = "My HTTPS",
            request = (originalGithub.request as ProbeRequest.Http).copy(url = URI("https://example.net/")),
        )
        val removed = initial.extendedProbeIds.single()
        val edited = initial.copy(
            preset = initial.preset.copy(probes = initial.preset.probes.map { if (it.id == revised.id) revised else it }),
            networkControlProbeIds = initial.networkControlProbeIds - revised.id,
            disabledProbeIds = setOf(revised.id),
        ).removeProbe(removed)
        val newComponent = template.components.first().copy(id = "additional", group = "New group")
        val updatedTemplate = template.copy(
            version = 2,
            components = template.components.filterNot { it.id == "selectel-speedtest-tls" } + newComponent,
        )
        val preview = checkNotNull(updatedTemplate.previewUpdate(edited))
        assertEquals(listOf(newComponent.config.name), preview.added)
        assertEquals(listOf("Selectel Speedtest (TLS)"), preview.retired)
        assertEquals(listOf("My HTTPS"), preview.different)

        val updated = updatedTemplate.update(edited)
        val link = checkNotNull(updated.template)
        val newId = link.components.getValue("additional")
        assertEquals(2, link.version)
        assertEquals("Custom name", updated.name)
        assertEquals(revised, updated.preset.probes.single { it.id == revised.id })
        assertEquals(setOf(newId, revised.id), updated.disabledProbeIds)
        assertFalse(revised.id in updated.networkControlProbeIds)
        assertEquals(removed, link.components.getValue("yandex-dns-udp"))
        assertFalse(updated.preset.probes.any { it.id == removed })
        assertEquals(updated, updatedTemplate.update(updated))

        val copy = copyMonitoringProfile(updated, ProfileId("copy"), "Copy")
        val copiedLink = checkNotNull(copy.template)
        assertFalse(copiedLink.components.getValue("yandex-dns-udp") == removed)
        assertFalse(copy.preset.probes.any { it.id == copiedLink.components.getValue("yandex-dns-udp") })
        assertTrue(copiedLink.components.getValue("additional") in copy.disabledProbeIds)
    }
}
