package io.github.chuck852.linksonda.network

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.LinkSondaApplication
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.addOrReplaceProbe
import io.github.chuck852.linksonda.domain.copyMonitoringProfile
import io.github.chuck852.linksonda.domain.newMonitoringProfile
import io.github.chuck852.linksonda.storage.StorageFixtures
import java.net.URI
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UserHttpsApprovalsTest {
    private val resolver = CatalogProbeEndpointResolver()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val preferences get() = context.getSharedPreferences("user-https-approvals", Context.MODE_PRIVATE)

    @Before
    fun clearApprovals() {
        preferences.edit().clear().commit()
    }

    @Test
    fun grantMatchesOnlyTheCanonicalMethodHostPortPathAndRawQuery() = runBlocking {
        val store = UserHttpsApprovals(context)
        val original = config("HTTPS://OWN.EXAMPLE.TEST:443/a%2Fb?region=eu&mode=status")
        val canonicalUrl = "https://own.example.test/a%2Fb?region=eu&mode=status"
        val candidate = requireNotNull(store.candidate(original))
        assertEquals(UserHttpsApprovalTarget("HTTPS:GET:$canonicalUrl", canonicalUrl, HttpMethod.GET), candidate)
        assertEquals(candidate, approvalTargetFromKey(candidate.targetKey))
        assertFalse(store.allows(executionTarget(original)))

        assertTrue(store.update(candidate.targetKey, approved = true))
        assertTrue(store.allows(executionTarget(config(canonicalUrl))))
        val different = listOf(
            config(canonicalUrl, HttpMethod.HEAD),
            config("https://other.example.test/a%2Fb?region=eu&mode=status"),
            config("https://own.example.test:8443/a%2Fb?region=eu&mode=status"),
            config("https://own.example.test/a/b?region=eu&mode=status"),
            config("https://own.example.test/a%2Fb?region=us&mode=status"),
            config("https://own.example.test/a%2Fb?mode=status&region=eu"),
        )
        for (probe in different) {
            assertFalse(probe.request.toString(), store.allows(executionTarget(probe)))
        }
        assertNull(store.candidate(config("http://own.example.test/a%2Fb")))
    }

    @Test
    fun copiedProfileUsesExistingGrantWithoutCreatingAnIndependentOne() = runBlocking {
        val store = UserHttpsApprovals(context)
        val probe = config("https://own.example.test/health", HttpMethod.HEAD)
        val source = newMonitoringProfile(ProfileId("original"), "Original").addOrReplaceProbe(probe, "Own")
        val copied = copyMonitoringProfile(source, ProfileId("copy"), "Copy").preset.probes.single()
        val target = requireNotNull(store.candidate(probe))
        assertNotEquals(probe.id, copied.id)
        assertEquals(target, store.candidate(copied))
        assertFalse(store.allows(executionTarget(copied)))

        assertTrue(store.update(target.targetKey, approved = true))
        assertTrue(store.allows(executionTarget(probe)))
        assertTrue(store.allows(executionTarget(copied)))
        assertTrue(store.update(target.targetKey, approved = false))
        assertFalse(store.allows(executionTarget(probe)))
        assertFalse(store.allows(executionTarget(copied)))
    }

    @Test
    fun catalogsAndAliasesCannotBeApprovedEvenWhenTheyAreHandEntered() = runBlocking {
        val store = UserHttpsApprovals(context)
        for (url in listOf(
            "https://cp.cloudflare.com/",
            "https://DNS.GOOGLE.:443/custom",
            "https://8.8.8.8:8443/other",
            "https://one.one.one.one/test",
        )) {
            val probe = config(url)
            val endpoint = resolver.resolve(probe)
            assertNull(url, store.candidate(probe))
            assertFalse(url, store.update(endpoint.targetKey, approved = true))
        }

        val savedKey = "HTTPS:GET:https://dns.google/custom"
        preferences.edit().putStringSet("approved-keys", setOf(savedKey)).commit()
        val spoofedIdentity = ProbeEndpointIdentity(
            endpointKey = "dns.google",
            infrastructureKey = "dns.google",
            admissionGroup = "user:dns.google",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            allowedProtocols = setOf(ProbeProtocol.HTTPS),
            allowedTargets = setOf(savedKey),
        )
        assertFalse(UserHttpsApprovals(context).allows(ProbeExecutionTarget(spoofedIdentity, ProbeProtocol.HTTPS, savedKey)))
    }

    @Test
    fun grantsAndRevokesAreSerializedAndPersistBeforeTheFlowPublishes() = runBlocking {
        val probe = config("https://own.example.test/")
        val target = executionTarget(probe)
        val other = executionTarget(config("https://own.example.test/other"))
        val store = UserHttpsApprovals(context)
        assertEquals(emptySet<String>(), store.approvedKeys.value)

        val first = async { store.update(target.targetKey, approved = true) }
        val second = async { store.update(other.targetKey, approved = true) }
        assertTrue(first.await())
        assertTrue(second.await())
        val both = setOf(target.targetKey, other.targetKey)
        assertEquals(both, store.approvedKeys.first())
        assertEquals(both, UserHttpsApprovals(context).approvedKeys.first())

        assertTrue(store.update(target.targetKey, approved = false))
        assertFalse(store.allows(target))
        assertEquals(setOf(other.targetKey), store.approvedKeys.first())
        val reopened = UserHttpsApprovals(context)
        assertFalse(reopened.allows(target))
        assertTrue(reopened.allows(other))
    }

    @Test
    fun savedProfileEligibilityReactsToApprovalsAndPreservesExistingHistory() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LinkSondaApplication>()
        val probe = config("https://own.example.test/observed")
        val profile = newMonitoringProfile(ProfileId("approval-test"), "Approval profile")
            .addOrReplaceProbe(probe, "Own")
        app.profileRepository.saveProfile(profile)
        val historical = StorageFixtures.completed(config = probe).copy(executionMode = ProbeMode.MANUAL)
        app.resultRepository.saveResult(historical, StorageFixtures.network())
        val eligible = app.monitoring.eligibleProfiles
        val key = requireNotNull(app.userHttpsApprovals.candidate(probe)).targetKey

        assertFalse(profile.id in eligible.first())
        assertFalse(app.setSavedHttpsApproval(profile.id, probe.key, "$key?changed", true))
        assertTrue(app.setSavedHttpsApproval(profile.id, probe.key, key, true))
        withTimeout(5.seconds) { eligible.first { profile.id in it } }
        assertTrue(app.hasMonitoringTargets(profile, app.userHttpsApprovals.approvedKeys.value))

        assertTrue(app.setSavedHttpsApproval(profile.id, probe.key, key, false))
        withTimeout(5.seconds) { eligible.first { profile.id !in it } }
        assertFalse(app.hasMonitoringTargets(profile, app.userHttpsApprovals.approvedKeys.value))
        assertEquals(profile, app.profileRepository.readProfile(profile.id))
        assertEquals(listOf(historical), app.resultRepository.observeResults(historical.context).first())
    }

    @Test
    fun corruptApprovalSetFailsClosedAndDoesNotRestoreAnyGrant() = runBlocking {
        val target = executionTarget(config("https://own.example.test/"))
        for (records in listOf(setOf(target.targetKey, "corrupt"), setOf(target.targetKey, "HTTP:GET:http://example.test/"))) {
            preferences.edit().putStringSet("approved-keys", records).commit()
            val store = UserHttpsApprovals(context)
            assertEquals(emptySet<String>(), store.approvedKeys.value)
            assertFalse(store.allows(target))
            assertFalse(store.update(target.targetKey, approved = true))
        }

        preferences.edit().putString("approved-keys", "not a set").commit()
        val wrongType = UserHttpsApprovals(context)
        assertEquals(emptySet<String>(), wrongType.approvedKeys.value)
        assertFalse(wrongType.allows(target))
    }

    @Test
    fun ipv6PortIsSeparateFromTheCanonicalAddress() {
        val store = UserHttpsApprovals(context)
        val port = requireNotNull(store.candidate(config("https://[2001:0db8:0:0::1]:8443/health")))
        val address = requireNotNull(store.candidate(config("https://[2001:db8::1:8443]/health")))
        assertEquals("HTTPS:GET:https://[2001:db8::1]:8443/health", port.targetKey)
        assertNotEquals(port, address)
    }

    @Test
    fun parserRejectsMalformedOrRewrittenRequests() {
        val store = UserHttpsApprovals(context)
        for (url in listOf(
            "https://own.example.test/a/../b",
            "https://own.example.test/a/%2e%2E/b",
        )) {
            assertNull(url, store.candidate(config(url)))
        }

        val persisted = listOf(
            "HTTPS:POST:https://own.example.test/",
            "HTTPS:GET:https://OWN.EXAMPLE.TEST:443",
            "HTTPS:GET:https://user@own.example.test/",
            "HTTPS:GET:https://own.example.test/#fragment",
            "HTTPS:GET:https://own.example.test/?token=value",
            "HTTPS:GET:https://own.example.test:65536/",
            "HTTPS:GET:https://2001:db8::1:8443/health",
        )
        for (key in persisted) assertNull(key, approvalTargetFromKey(key))
    }

    private fun executionTarget(probe: ProbeConfig): ProbeExecutionTarget {
        val endpoint = resolver.resolve(probe)
        return ProbeExecutionTarget(endpoint.identity, ProbeProtocol.HTTPS, endpoint.targetKey)
    }

    private fun config(url: String, method: HttpMethod = HttpMethod.GET) = ProbeConfig(
        id = ProbeId("custom:user-owned"),
        name = "User owned HTTPS",
        request = ProbeRequest.Http(URI(url), method, HttpExpectation(200..299)),
        timeout = 5.seconds,
    )
}
