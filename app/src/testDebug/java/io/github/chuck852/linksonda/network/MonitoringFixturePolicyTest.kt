package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MonitoringFixturePolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    private val health = attempt("/health")
    private val slow = attempt("/slow")

    @Test
    fun fixtureApprovesOnlyTheTwoOptedInHttpsGetTargetsAndTheirTransportHops() {
        val allowed = setOf(health.targetKey, slow.targetKey)
        for (attempt in listOf(health, slow)) {
            for (role in listOf(ProbeAttemptRole.PRIMARY, ProbeAttemptRole.TRANSPORT)) {
                val hop = attempt.copy(role = role)
                val identity = requireNotNull(localMonitoringFixtureIdentity(hop, enabled = true))
                assertEquals(ProbeEndpointApproval.BACKGROUND_APPROVED, identity.approval)
                assertEquals(allowed, identity.allowedTargets)
                assertEquals(setOf(ProbeProtocol.HTTPS), identity.allowedProtocols)
                assertNull(localMonitoringFixtureIdentity(hop, enabled = false))
            }
        }

        val disallowed = mapOf(
            "redirect, even to an allowed URL" to health.copy(role = ProbeAttemptRole.REDIRECT),
            "bootstrap" to health.copy(role = ProbeAttemptRole.DNS_BOOTSTRAP),
            "fallback" to health.copy(role = ProbeAttemptRole.FALLBACK),
            "alternate port" to health.copy(targetKey = "HTTPS:GET:https://127.0.0.1:18474/health"),
            "alternate path" to attempt("/anything"),
            "encoded path" to attempt("/h%65alth"),
            "query" to attempt("/health?one=1"),
            "other method" to health.copy(targetKey = "HTTPS:HEAD:https://127.0.0.1:18473/health"),
            "other protocol" to health.copy(protocol = ProbeProtocol.HTTP),
            "local alias" to health.copy(endpointKey = "localhost"),
            "foreign infrastructure" to health.copy(infrastructureKey = "example.test"),
            "external HTTPS" to health.copy(
                targetKey = "HTTPS:GET:https://example.test:18473/health",
                endpointKey = "example.test",
                infrastructureKey = "example.test",
            ),
        )
        for ((name, attempt) in disallowed) {
            assertNull(name, localMonitoringFixtureIdentity(attempt, enabled = true))
        }
    }

    @Test
    fun productionCatalogAndUserPolicyDoNotApproveBackgroundTargets() {
        assertFalse(BuiltInCatalogExecutionSource.targets().any { it.approval == ProbeEndpointApproval.BACKGROUND_APPROVED })
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, BuiltInCatalogExecutionSource.policyFor(health)?.approval)
        val custom = health.copy(
            endpointKey = "example.test",
            infrastructureKey = "example.test",
            targetKey = "HTTPS:GET:https://example.test/health",
        )
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, BuiltInCatalogExecutionSource.policyFor(custom)?.approval)
    }

    @Test
    fun manualAndBackgroundSharePersistedRetryAfterAndAttemptBudget() = runBlocking {
        val file = File(temporary.root, "admission.json")
        val now = Instant.parse("2026-11-29T18:00:00Z")
        val retryAt = now.plusSeconds(1_200)
        val policy = AdmissionPolicy(groupDailyLimit = 1)
        val fixture = ProbeEndpointPolicyIndex { localMonitoringFixtureIdentity(it, enabled = true) }
        val healthTarget = target(health)
        val slowTarget = target(slow)
        val manual = AdmissionController(FileAdmissionStore(file), fixture, policy, Clock.fixed(now, ZoneOffset.UTC))
            .scoped(healthTarget, ProbeMode.MANUAL)
        assertEquals(AdmissionDecision.Allowed, manual.authorize(health))
        manual.reportRestriction(health, RestrictionReason.RATE_LIMITED, retryAt)

        val afterRestart = AdmissionController(
            FileAdmissionStore(file),
            fixture,
            policy,
            Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC),
        )
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, retryAt),
            afterRestart.authorizeExecution(slowTarget, ProbeMode.BACKGROUND),
        )

        val afterCooldown = AdmissionController(
            FileAdmissionStore(file),
            fixture,
            policy,
            Clock.fixed(retryAt, ZoneOffset.UTC),
        )
        assertEquals(
            AdmissionDecision.Denied(SkipReason.BUDGET, now.plusSeconds(86_400)),
            afterCooldown.scoped(slowTarget, ProbeMode.BACKGROUND).authorize(slow),
        )
        assertEquals(1, FileAdmissionStore(file).snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    private fun target(attempt: ProbeAttempt) = ProbeExecutionTarget(
        requireNotNull(localMonitoringFixtureIdentity(attempt, enabled = true)),
        attempt.protocol,
        attempt.targetKey,
    )

    private fun attempt(path: String) = ProbeAttempt(
        targetKey = "HTTPS:GET:https://127.0.0.1:18473$path",
        protocol = ProbeProtocol.HTTPS,
        role = ProbeAttemptRole.PRIMARY,
        endpointKey = "127.0.0.1",
        infrastructureKey = "127.0.0.1",
    )
}
