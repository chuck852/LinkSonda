package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdmissionControllerRestrictionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun file(name: String = "admission.json"): File =
        File(temporary.newFolder(), name)

    private fun controller(
        store: AdmissionStore,
        index: MapPolicyIndex,
        clock: MutableClock,
        policy: AdmissionPolicy = permissivePolicy(),
    ): AdmissionController = AdmissionController(store, index, policy, clock, Random(7))

    @Test
    fun shortRetryAfterNeverShortensTheReasonBackoff() = runBlocking {
        data class Backoff(val reason: RestrictionReason, val baseSeconds: Long)

        val cases = listOf(
            Backoff(RestrictionReason.RATE_LIMITED, 15 * 60),
            Backoff(RestrictionReason.ACCESS_DENIED, 60 * 60),
            Backoff(RestrictionReason.CHALLENGE, 6 * 60 * 60),
        )
        cases.forEachIndexed { index, case ->
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val identity = testIdentity("short-header$index.example")
            val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
            val controller = controller(FileAdmissionStore(file("short-$index.json")), index, clock)
            val attempt = testAttempt(identity.endpointKey)
            val target = testTarget(identity)

            controller.reportRestriction(
                attempt,
                case.reason,
                clock.current.plusSeconds(5),
            )

            val next = assertCooldown(
                clock.current.plusSeconds(case.baseSeconds),
                controller.authorizeExecution(target, ProbeMode.MANUAL),
            )
            assertTrue(
                "$case: $next",
                next <= clock.current.plusSeconds(case.baseSeconds + case.baseSeconds / 10 + 1),
            )

            clock.current = next.minusSeconds(1)
            assertDenied(SkipReason.COOLDOWN, controller.authorizeExecution(target, ProbeMode.MANUAL), next)
            clock.current = next
            assertEquals(
                AdmissionDecision.Allowed,
                controller.scoped(target, ProbeMode.MANUAL).authorize(attempt),
            )
        }
    }

    @Test
    fun longerRetryAfterIsHonouredAndNeverShortenedByALaterHeader() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val identity = testIdentity("header.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val controller = controller(FileAdmissionStore(file()), index, clock)
        val attempt = testAttempt(identity.endpointKey)
        val twoHours = clock.current.plusSeconds(2 * 3_600)

        controller.reportRestriction(attempt, RestrictionReason.RATE_LIMITED, twoHours)
        assertCooldown(twoHours, controller.authorizeExecution(testTarget(identity), ProbeMode.MANUAL))

        clock.current = clock.current.plusSeconds(60)
        controller.reportRestriction(
            attempt,
            RestrictionReason.RATE_LIMITED,
            clock.current.plusSeconds(5),
        )
        assertCooldown(twoHours, controller.authorizeExecution(testTarget(identity), ProbeMode.MANUAL))

        clock.current = twoHours.plusSeconds(1)
        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(testTarget(identity), ProbeMode.MANUAL).authorize(attempt),
        )
    }

    @Test
    fun missingRetryAfterUsesReasonBackoffWithJitterAndNeverShortensIt() = runBlocking {
        data class Backoff(val reason: RestrictionReason, val baseSeconds: Long)

        val cases = listOf(
            Backoff(RestrictionReason.RATE_LIMITED, 15 * 60),
            Backoff(RestrictionReason.ACCESS_DENIED, 60 * 60),
            Backoff(RestrictionReason.CHALLENGE, 6 * 60 * 60),
        )
        cases.forEachIndexed { index, case ->
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val identity = testIdentity("backoff$index.example")
            val policyIndex = MapPolicyIndex(mapOf(identity.endpointKey to identity))
            val controller = controller(
                FileAdmissionStore(file("backoff-$index.json")),
                policyIndex,
                clock,
            )
            controller.reportRestriction(
                testAttempt(identity.endpointKey),
                case.reason,
                null,
            )
            val decision = controller.authorizeExecution(testTarget(identity), ProbeMode.MANUAL)
            val next = assertCooldown(
                clock.current.plusSeconds(case.baseSeconds),
                decision,
            )
            assertTrue(
                "$case: $next",
                next <= clock.current.plusSeconds(case.baseSeconds + case.baseSeconds / 10 + 1),
            )
        }
    }

    @Test
    fun accessDeniedAndChallengeCoolOnlyTheReportedHop() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val initial = testIdentity("initial.example", group = "initial")
        val redirect = testIdentity("redirect.example", group = "redirect")
        val index = MapPolicyIndex(
            mapOf(initial.endpointKey to initial, redirect.endpointKey to redirect),
        )
        val store = FileAdmissionStore(file())
        val controller = controller(store, index, clock)
        val admission = controller.scoped(testTarget(initial), ProbeMode.MANUAL)
        val initialAttempt = testAttempt(initial.endpointKey)
        val redirectAttempt = testAttempt("redirect.example", role = ProbeAttemptRole.REDIRECT)

        assertEquals(AdmissionDecision.Allowed, admission.authorize(initialAttempt))
        admission.reportRestriction(redirectAttempt, RestrictionReason.ACCESS_DENIED, null)
        assertDenied(
            SkipReason.COOLDOWN,
            admission.authorize(redirectAttempt),
            clock.current.plusSeconds(60 * 60),
        )
        assertEquals(AdmissionDecision.Allowed, admission.authorize(initialAttempt))
        assertTrue(store.snapshot().cooldowns.containsKey(groupAdmissionScope("redirect")))
        assertTrue(store.snapshot().cooldowns.containsKey(endpointAdmissionScope("redirect.example")))
        assertTrue(!store.snapshot().cooldowns.containsKey(groupAdmissionScope("initial")))

        admission.reportRestriction(testAttempt(initial.endpointKey), RestrictionReason.CHALLENGE, null)
        assertDenied(
            SkipReason.COOLDOWN,
            admission.authorize(initialAttempt),
            clock.current.plusSeconds(6 * 60 * 60),
        )
        Unit
    }

    @Test
    fun cooldownSurvivesRestart() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val path = file()
        val identity = testIdentity("restart-cooldown.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        controller(FileAdmissionStore(path), index, clock).reportRestriction(
            testAttempt(identity.endpointKey),
            RestrictionReason.CHALLENGE,
            null,
        )

        val restarted = controller(FileAdmissionStore(path), index, clock)
        assertCooldown(
            clock.current.plusSeconds(6 * 60 * 60),
            restarted.authorizeExecution(testTarget(identity), ProbeMode.MANUAL),
        )
        Unit
    }

    @Test
    fun storageFailureKeepsInMemoryCooldownAndNeverFakesSuccess() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val identity = testIdentity("failing.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val store = ToggleFailureStore(FileAdmissionStore(file()))
        val controller = controller(store, index, clock)
        val attempt = testAttempt(identity.endpointKey)

        store.failUpdates = true
        controller.reportRestriction(
            attempt,
            RestrictionReason.ACCESS_DENIED,
            clock.current.plusSeconds(3_600),
        )

        val denied = controller.authorizeExecution(testTarget(identity), ProbeMode.MANUAL)
        val until = requireNotNull(assertDenied(SkipReason.COOLDOWN, denied, clock.current.plusSeconds(60 * 60)))
        assertTrue(store.snapshot().cooldowns.isEmpty())

        store.failUpdates = false
        assertDenied(
            SkipReason.COOLDOWN,
            controller.scoped(testTarget(identity), ProbeMode.MANUAL).authorize(attempt),
            until,
        )
        clock.current = until.plusSeconds(1)
        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(testTarget(identity), ProbeMode.MANUAL).authorize(attempt),
        )
    }

    @Test
    fun reportRestrictionDoesNotThrowOrResetACorruptStore() = runBlocking {
        val path = file()
        path.writeText("{not-json")
        val identity = testIdentity("corrupt-report.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val controller = controller(FileAdmissionStore(path), index, MutableClock(Instant.now()))

        controller.reportRestriction(
            testAttempt(identity.endpointKey),
            RestrictionReason.CHALLENGE,
            null,
        )

        assertEquals("{not-json", path.readText())
        assertDenied(
            SkipReason.NOT_ALLOWED,
            controller.authorizeExecution(testTarget(identity), ProbeMode.MANUAL),
            null,
        )
        assertDenied(
            SkipReason.NOT_ALLOWED,
            controller.scoped(testTarget(identity), ProbeMode.MANUAL)
                .authorize(testAttempt(identity.endpointKey)),
            null,
        )
        assertEquals("{not-json", path.readText())
        Unit
    }

    @Test
    fun systemDnsAndUnknownRestrictionsUseTheirOwnGroups() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val store = FileAdmissionStore(file())
        val controller = controller(store, MapPolicyIndex(emptyMap()), clock)
        val systemAttempt = ProbeAttempt(
            targetKey = "DNS_SYSTEM:example.com/1",
            protocol = ProbeProtocol.DNS_SYSTEM,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = "example.com",
            infrastructureKey = "system-dns",
        )
        val userAttempt = testAttempt("user.example")
        val systemIdentity = testIdentity(
            "example.com",
            group = "system-dns",
            protocols = setOf(ProbeProtocol.DNS_SYSTEM),
            targets = setOf(systemAttempt.targetKey),
        )
        val systemTarget = testTarget(
            systemIdentity,
            protocol = ProbeProtocol.DNS_SYSTEM,
            targetKey = systemAttempt.targetKey,
        )

        controller.reportRestriction(systemAttempt, RestrictionReason.RATE_LIMITED, null)
        controller.reportRestriction(userAttempt, RestrictionReason.RATE_LIMITED, null)

        val snapshot = store.snapshot()
        assertTrue(snapshot.cooldowns.containsKey(groupAdmissionScope("system-dns")))
        assertTrue(snapshot.cooldowns.containsKey(groupAdmissionScope("user:user.example")))
        assertDenied(
            SkipReason.COOLDOWN,
            controller.scoped(systemTarget, ProbeMode.MANUAL).authorize(systemAttempt),
            clock.current.plusSeconds(60),
        )
        Unit
    }

    private fun assertDenied(
        reason: SkipReason,
        decision: AdmissionDecision,
        minimumUntil: Instant?,
    ): Instant? {
        assertTrue("$reason: $decision", decision is AdmissionDecision.Denied)
        assertEquals(reason, (decision as AdmissionDecision.Denied).reason)
        val next = decision.nextAllowedAt
        if (minimumUntil != null) {
            assertTrue("$next must be >= $minimumUntil", next != null && !next.isBefore(minimumUntil))
        }
        return next
    }

    private fun assertCooldown(minimumUntil: Instant, decision: AdmissionDecision): Instant {
        val next = assertDenied(SkipReason.COOLDOWN, decision, minimumUntil)
        return requireNotNull(next) { "missing nextAllowedAt" }
    }

    private class ToggleFailureStore(private val delegate: FileAdmissionStore) : AdmissionStore {
        var failUpdates = false

        override suspend fun snapshot(): AdmissionSnapshot = delegate.snapshot()

        override suspend fun <T> update(transform: (AdmissionSnapshot) -> AdmissionUpdate<T>): T {
            if (failUpdates) throw IOException("controlled storage failure")
            return delegate.update(transform)
        }
    }
}
