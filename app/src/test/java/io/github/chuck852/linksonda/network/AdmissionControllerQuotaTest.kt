package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdmissionControllerQuotaTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun file(name: String = "admission.json"): File =
        File(temporary.newFolder(), name)

    private fun controller(
        store: AdmissionStore,
        index: MapPolicyIndex,
        policy: AdmissionPolicy = permissivePolicy(),
        clock: MutableClock = MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
    ): AdmissionController = AdmissionController(store, index, policy, clock)

    @Test
    fun groupLimitIsEnforcedAcrossEndpoints() = runBlocking {
        val limits = ProbeEndpointLimits(groupDailyLimit = 2, endpointDailyLimit = 100)
        val first = testIdentity("first.example", group = "shared", limits = limits)
        val second = testIdentity("second.example", group = "shared", limits = limits)
        val index = MapPolicyIndex(
            mapOf(first.endpointKey to first, second.endpointKey to second),
        )
        val admission = controller(FileAdmissionStore(file()), index)
            .scoped(testTarget(first), ProbeMode.MANUAL)

        assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt("first.example")))
        assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt("second.example")))
        val denied = admission.authorize(testAttempt("first.example"))
        assertDenied(SkipReason.BUDGET, denied)
        assertNotNull((denied as AdmissionDecision.Denied).nextAllowedAt)
    }

    @Test
    fun endpointLimitIsEnforcedAcrossTargets() = runBlocking {
        val firstTarget = httpsTargetKey("endpoint.example", path = "/one")
        val secondTarget = httpsTargetKey("endpoint.example", path = "/two")
        val identity = testIdentity(
            "endpoint.example",
            limits = ProbeEndpointLimits(groupDailyLimit = 100, endpointDailyLimit = 2),
            targets = setOf(firstTarget, secondTarget),
        )
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val admission = controller(FileAdmissionStore(file()), index)
            .scoped(testTarget(identity, targetKey = firstTarget), ProbeMode.MANUAL)

        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(testAttempt("endpoint.example", targetKey = firstTarget)),
        )
        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(testAttempt("endpoint.example", targetKey = secondTarget)),
        )
        assertDenied(
            SkipReason.BUDGET,
            admission.authorize(testAttempt("endpoint.example", targetKey = firstTarget)),
        )
    }

    @Test
    fun globalPerMinuteLimitIsEnforced() = runBlocking {
        val identity = testIdentity("global.example", approval = ProbeEndpointApproval.BACKGROUND_APPROVED)
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val admission = controller(
            FileAdmissionStore(file()),
            index,
            policy = permissivePolicy(globalPerMinute = 6),
        ).scoped(testTarget(identity), ProbeMode.BACKGROUND)

        repeat(6) { indexAttempt ->
            assertEquals(
                "attempt $indexAttempt",
                AdmissionDecision.Allowed,
                admission.authorize(testAttempt(identity.endpointKey)),
            )
        }
        val denied = admission.authorize(testAttempt(identity.endpointKey))
        assertDenied(SkipReason.BUDGET, denied)
        assertNotNull((denied as AdmissionDecision.Denied).nextAllowedAt)
    }

    @Test
    fun globalDailyLimitIsEnforced() = runBlocking {
        val identity = testIdentity("daily.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val admission = controller(
            FileAdmissionStore(file()),
            index,
            policy = permissivePolicy(globalDailyLimit = 2),
        ).scoped(testTarget(identity), ProbeMode.MANUAL)

        repeat(2) {
            assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt(identity.endpointKey)))
        }
        assertDenied(SkipReason.BUDGET, admission.authorize(testAttempt(identity.endpointKey)))
    }

    @Test
    fun twentyParallelAuthorizationsNeverOversubscribe() = runBlocking {
        val identity = testIdentity("parallel.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val store = FileAdmissionStore(file())
        val admission = controller(
            store,
            index,
            policy = permissivePolicy(globalPerMinute = 10),
        ).scoped(testTarget(identity), ProbeMode.MANUAL)

        val decisions = coroutineScope {
            (1..40).map {
                async(Dispatchers.Default) { admission.authorize(testAttempt(identity.endpointKey)) }
            }.map { it.await() }
        }
        val allowed = decisions.count { it == AdmissionDecision.Allowed }
        assertEquals(10, allowed)
        assertEquals(30, decisions.count { it is AdmissionDecision.Denied })
        assertEquals(10, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    @Test
    fun cancelledWaitersDoNotBlockOrCorruptTheStore() = runBlocking {
        val identity = testIdentity("cancel.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val store = FileAdmissionStore(file())
        val admission = controller(
            store,
            index,
            policy = permissivePolicy(globalPerMinute = 100),
        ).scoped(testTarget(identity), ProbeMode.MANUAL)

        var completedAllowed = 0
        coroutineScope {
            val jobs = (1..30).map {
                async(Dispatchers.Default) { admission.authorize(testAttempt(identity.endpointKey)) }
            }
            jobs.take(10).forEach { it.cancel() }
            jobs.forEach { job ->
                runCatching {
                    if (job.await() == AdmissionDecision.Allowed) completedAllowed++
                }
            }
        }

        // A grant can be persisted just before its waiter observes cancellation. That attempt is
        // conservatively consumed (known limit), so the store may contain up to one extra entry for
        // each cancelled waiter, never more, and the store must remain usable.
        val persisted = store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN)
        assertTrue("persisted=$persisted allowed=$completedAllowed", persisted >= completedAllowed)
        assertTrue("persisted=$persisted allowed=$completedAllowed", persisted <= completedAllowed + 10)
        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(testAttempt(identity.endpointKey)),
        )
    }

    @Test
    fun budgetSurvivesRestart() = runBlocking {
        val path = file()
        val identity = testIdentity("restart.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val policy = permissivePolicy(globalPerMinute = 100, globalDailyLimit = 6)
        val first = controller(FileAdmissionStore(path), index, policy)
            .scoped(testTarget(identity), ProbeMode.MANUAL)
        repeat(3) {
            assertEquals(AdmissionDecision.Allowed, first.authorize(testAttempt(identity.endpointKey)))
        }

        val secondStore = FileAdmissionStore(path)
        val secondController = controller(secondStore, index, policy)
        val second = secondController.scoped(testTarget(identity), ProbeMode.MANUAL)
        repeat(3) {
            assertEquals(AdmissionDecision.Allowed, second.authorize(testAttempt(identity.endpointKey)))
        }
        assertDenied(
            SkipReason.BUDGET,
            secondController.authorizeExecution(testTarget(identity), ProbeMode.MANUAL),
        )
        assertEquals(6, secondStore.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    @Test
    fun networkProfileAndCatalogSourceDoNotPartitionTheBudget() = runBlocking {
        val path = file()
        val identity = testIdentity("shared-budget.example")
        val firstIndex = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val secondIndex = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val store = FileAdmissionStore(path)
        val first = controller(store, firstIndex, permissivePolicy())
            .scoped(testTarget(identity), ProbeMode.MANUAL)
        val second = controller(store, secondIndex, permissivePolicy())
            .scoped(testTarget(identity), ProbeMode.MANUAL)

        repeat(3) {
            assertEquals(AdmissionDecision.Allowed, first.authorize(testAttempt(identity.endpointKey)))
        }
        repeat(3) {
            assertEquals(AdmissionDecision.Allowed, second.authorize(testAttempt(identity.endpointKey)))
        }
        assertDenied(SkipReason.BUDGET, second.authorize(testAttempt(identity.endpointKey)))

        val snapshot = store.snapshot()
        assertEquals(
            setOf(GLOBAL_ADMISSION_SCOPE, groupAdmissionScope(identity.admissionGroup), endpointAdmissionScope(identity.endpointKey)),
            snapshot.attempts.keys,
        )
        assertTrue(snapshot.attempts.keys.none { it.contains("network") || it.contains("profile") })
    }

    @Test
    fun pruningRemovesOldAttemptsAndExpiredCooldownsButKeepsActiveCooldowns() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val store = FileAdmissionStore(file())
        val first = testIdentity("prune-a.example", group = "prune-a")
        val second = testIdentity("prune-b.example", group = "prune-b")
        val expired = testIdentity("prune-c.example", group = "prune-c")
        val index = MapPolicyIndex(
            listOf(first, second, expired).associateBy { it.endpointKey },
        )
        val controller = controller(store, index, permissivePolicy(), clock)

        controller.reportRestriction(
            testAttempt(first.endpointKey),
            RestrictionReason.ACCESS_DENIED,
            clock.current.plusSeconds(48 * 3_600),
        )
        controller.reportRestriction(
            testAttempt(expired.endpointKey),
            RestrictionReason.RATE_LIMITED,
            clock.current.plusSeconds(3_600),
        )
        val admission = controller.scoped(testTarget(second), ProbeMode.MANUAL)
        assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt(second.endpointKey)))

        val firstAttemptAt = clock.current
        clock.current = clock.current.plusSeconds(25 * 3_600)
        assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt(second.endpointKey)))

        val snapshot = store.snapshot()
        val groupSecond = groupAdmissionScope(second.admissionGroup)
        assertTrue(
            "old attempt timestamps must be pruned",
            snapshot.attempts.getValue(groupSecond).all { it == clock.current },
        )
        assertTrue(
            "active group cooldown must survive pruning",
            snapshot.cooldowns.containsKey(groupAdmissionScope(first.admissionGroup)),
        )
        assertTrue(
            "active endpoint cooldown must survive pruning",
            snapshot.cooldowns.containsKey(endpointAdmissionScope(first.endpointKey)),
        )
        assertTrue(
            "expired cooldown must be pruned",
            !snapshot.cooldowns.containsKey(groupAdmissionScope(expired.admissionGroup)),
        )
        assertTrue(snapshot.attempts.values.flatten().none { it == firstAttemptAt })
    }

    @Test
    fun actualAttemptsAndCommittedReservationsArePersistedSeparately() = runBlocking {
        val path = file()
        val store = FileAdmissionStore(path)
        val identity = testIdentity("audit.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val admission = controller(store, index).scoped(testTarget(identity), ProbeMode.MANUAL)

        assertEquals(AdmissionDecision.Allowed, admission.authorize(testAttempt(identity.endpointKey)))

        val snapshot = store.snapshot()
        val scopes = setOf(
            GLOBAL_ADMISSION_SCOPE,
            groupAdmissionScope(identity.admissionGroup),
            endpointAdmissionScope(identity.endpointKey),
        )
        assertEquals(scopes, snapshot.attempts.keys)
        assertEquals(1, snapshot.reservations.size)
        val reservation = snapshot.reservations.single()
        assertEquals(scopes, reservation.scopes)
        assertEquals(reservation.createdAt, reservation.committedAt)
        snapshot.attempts.values.forEach { assertEquals(1, it.size) }

        val text = path.readText()
        assertTrue(text.contains("\"attempts\""))
        assertTrue(text.contains("\"reservations\""))
        assertTrue(reservation.id.isNotBlank())
    }

    private fun assertDenied(reason: SkipReason, decision: AdmissionDecision) {
        assertTrue("$reason: $decision", decision is AdmissionDecision.Denied)
        assertEquals(reason, (decision as AdmissionDecision.Denied).reason)
    }
}
