package io.github.chuck852.linksonda.catalog

import io.github.chuck852.linksonda.domain.ProfileId
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogProfileTest {
    @Test
    fun createsAnIndependentProfileFromARunnablePreset() {
        val target = BuiltInCatalog.targets.single { it.catalogId == "cloudflare-dns-doh" }
        val profile = catalogTargetToProfile(target, ProfileId("profile-test"))

        assertEquals("Cloudflare 1.1.1.1 (DoH)", profile.name)
        assertEquals(1, profile.preset.probes.size)
        assertEquals("cloudflare-1-1-1-1", target.admissionGroup)
        assertEquals(300.seconds, profile.schedule.interval)
        assertEquals(profile.preset.probes.single().id, profile.groups.single().probeIds.single())
        assertTrue(profile.preset.probes.single().id.value.contains("cloudflare-dns-doh"))
        assertNotEquals(target.config!!.id, profile.preset.probes.single().id)
        assertEquals(target.config.request, profile.preset.probes.single().request)
    }

    @Test
    fun refusesDisabledAndRegionGatedPresets() {
        val disabled = BuiltInCatalog.targets.single { it.catalogId == "adguard-dns-udp" }
        assertThrows(IllegalArgumentException::class.java) {
            catalogTargetToProfile(disabled, ProfileId("profile-disabled"))
        }
        val quad9 = BuiltInCatalog.targets.single { it.catalogId == "quad9-dns-udp" }
        assertThrows(IllegalArgumentException::class.java) {
            catalogTargetToProfile(quad9, ProfileId("profile-quad9"))
        }
    }

    @Test
    fun everyExposedPresetMaterializes() {
        BuiltInCatalog.exposedTargets.forEach { target ->
            val profile = catalogTargetToProfile(target, ProfileId("profile-${target.catalogId}"))
            assertEquals(target.name, profile.name)
            assertEquals(1, profile.preset.probes.size)
            assertEquals(target.config!!.request, profile.preset.probes.single().request)
        }
    }

    @Test
    fun theProfileUsesANewProbeId() {
        val target = BuiltInCatalog.targets.first { it.exposed }
        val profile = catalogTargetToProfile(target, ProfileId("profile-new"))
        assertEquals("profile-new:${target.catalogId}", profile.preset.probes.single().id.value)
    }
}
