package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.SkipReason
import java.io.File
import java.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdmissionControllerPolicyTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun store(name: String = "admission.json"): FileAdmissionStore =
        FileAdmissionStore(File(temporary.newFolder(), name))

    private fun file(name: String = "admission.json"): File =
        File(temporary.newFolder(), name)

    private fun controller(
        identity: MapPolicyIndex,
        policy: AdmissionPolicy = permissivePolicy(),
        name: String = "admission.json",
    ): AdmissionController = AdmissionController(store(name), identity, policy)

    @Test
    fun approvalAndModeMatrix() = runBlocking {
        data class Case(
            val approval: ProbeEndpointApproval,
            val mode: ProbeMode,
            val allowed: Boolean,
        )

        val cases = listOf(
            Case(ProbeEndpointApproval.MANUAL_ONLY, ProbeMode.MANUAL, true),
            Case(ProbeEndpointApproval.MANUAL_ONLY, ProbeMode.BACKGROUND, false),
            Case(ProbeEndpointApproval.BACKGROUND_APPROVED, ProbeMode.MANUAL, true),
            Case(ProbeEndpointApproval.BACKGROUND_APPROVED, ProbeMode.BACKGROUND, true),
            Case(ProbeEndpointApproval.UNVERIFIED, ProbeMode.MANUAL, false),
            Case(ProbeEndpointApproval.UNVERIFIED, ProbeMode.BACKGROUND, false),
            Case(ProbeEndpointApproval.DISABLED, ProbeMode.MANUAL, false),
            Case(ProbeEndpointApproval.DISABLED, ProbeMode.BACKGROUND, false),
        )

        cases.forEachIndexed { index, case ->
            val identity = testIdentity("matrix$index.example", approval = case.approval)
            val indexMap = MapPolicyIndex(mapOf(identity.endpointKey to identity))
            val target = testTarget(identity)

            val eligibilityController = controller(indexMap, name = "eligibility-$index.json")
            val eligibility = eligibilityController.authorizeExecution(target, case.mode)
            if (case.allowed) {
                assertEquals("eligibility $case", AdmissionDecision.Allowed, eligibility)
            } else {
                assertDenied("eligibility $case", SkipReason.NOT_ALLOWED, eligibility)
            }

            val scopedController = controller(indexMap, name = "scoped-$index.json")
            val attempt = testAttempt(identity.endpointKey)
            val scopedDecision = scopedController.scoped(target, case.mode).authorize(attempt)
            if (case.allowed) {
                assertEquals("scoped $case", AdmissionDecision.Allowed, scopedDecision)
            } else {
                assertDenied("scoped $case", SkipReason.NOT_ALLOWED, scopedDecision)
            }
        }
    }

    @Test
    fun knownCatalogHostRejectsWrongProtocolPortAndTargetWithoutThrowing() = runBlocking {
        val source = BuiltInCatalogExecutionSource
        val endpoint = CatalogProbeEndpointResolver(source).resolve(
            requireNotNull(requireNotNull(source.target("google-public-dns-udp")).config),
        )
        val controller = AdmissionController(store(), source, permissivePolicy())
        val initial = ProbeExecutionTarget(
            endpoint.identity,
            ProbeProtocol.DNS_UDP,
            endpoint.targetKey,
        )
        val admission = controller.scoped(initial, ProbeMode.MANUAL)

        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(
                testAttempt(
                    host = "8.8.8.8",
                    protocol = ProbeProtocol.DNS_UDP,
                    targetKey = endpoint.targetKey,
                ),
            ),
        )

        val wrongProtocol = admission.authorize(
            ProbeAttempt(
                targetKey = "TCP:8.8.8.8:53",
                protocol = ProbeProtocol.TCP,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "8.8.8.8",
                infrastructureKey = "8.8.8.8",
            ),
        )
        assertDenied("wrong protocol", SkipReason.NOT_ALLOWED, wrongProtocol)

        val wrongPort = admission.authorize(
            ProbeAttempt(
                targetKey = "DNS_UDP:8.8.8.8:5353:example.com/1",
                protocol = ProbeProtocol.DNS_UDP,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "8.8.8.8",
                infrastructureKey = "8.8.8.8",
            ),
        )
        assertDenied("wrong port", SkipReason.NOT_ALLOWED, wrongPort)

        val wrongTargetName = admission.authorize(
            ProbeAttempt(
                targetKey = "DNS_UDP:8.8.8.8:53:other.example/1",
                protocol = ProbeProtocol.DNS_UDP,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "8.8.8.8",
                infrastructureKey = "8.8.8.8",
            ),
        )
        assertDenied("wrong target", SkipReason.NOT_ALLOWED, wrongTargetName)
    }

    @Test
    fun knownManualOnlyCatalogHostCannotRunInBackground() = runBlocking {
        val source = BuiltInCatalogExecutionSource
        val endpoint = CatalogProbeEndpointResolver(source).resolve(
            requireNotNull(requireNotNull(source.target("google-public-dns-udp")).config),
        )
        val controller = AdmissionController(store(), source, permissivePolicy())
        val target = ProbeExecutionTarget(
            endpoint.identity,
            ProbeProtocol.DNS_UDP,
            endpoint.targetKey,
        )

        assertDenied(
            "background manual-only",
            SkipReason.NOT_ALLOWED,
            controller.authorizeExecution(target, ProbeMode.BACKGROUND),
        )
    }

    @Test
    fun unknownHostIsManualOnlyAndUsesUserGroup() = runBlocking {
        val source = BuiltInCatalogExecutionSource
        val controller = AdmissionController(store(), source, permissivePolicy())
        val identity = requireNotNull(
            source.policyFor(testAttempt("unknown.example", protocol = ProbeProtocol.HTTPS)),
        )
        assertEquals("user:unknown.example", identity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, identity.approval)

        val target = testTarget(identity)
        assertEquals(AdmissionDecision.Allowed, controller.authorizeExecution(target, ProbeMode.MANUAL))
        assertDenied(
            "unknown background",
            SkipReason.NOT_ALLOWED,
            controller.authorizeExecution(target, ProbeMode.BACKGROUND),
        )

        assertDenied(
            "unknown background attempt",
            SkipReason.NOT_ALLOWED,
            controller.scoped(target, ProbeMode.BACKGROUND).authorize(testAttempt("unknown.example")),
        )
    }

    @Test
    fun perHopRedirectAndBootstrapAreRechecked() = runBlocking {
        val initial = testIdentity(
            "origin.example",
            group = "origin",
            approval = ProbeEndpointApproval.BACKGROUND_APPROVED,
        )
        val redirect = testIdentity(
            "redirect.example",
            group = "redirect",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
        )
        val bootstrap = testIdentity(
            "bootstrap.example",
            group = "bootstrap",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            protocols = setOf(ProbeProtocol.DNS_UDP),
            targets = setOf("DNS_UDP:bootstrap.example:53:example.com/1"),
        )
        val disabled = testIdentity(
            "disabled.example",
            group = "disabled",
            approval = ProbeEndpointApproval.DISABLED,
        )
        val unverified = testIdentity(
            "unverified.example",
            group = "unverified",
            approval = ProbeEndpointApproval.UNVERIFIED,
        )
        val index = MapPolicyIndex(
            listOf(initial, redirect, bootstrap, disabled, unverified)
                .associateBy { it.endpointKey },
        )
        val controller = controller(index)
        val target = testTarget(initial)

        val background = controller.scoped(target, ProbeMode.BACKGROUND)
        assertEquals(AdmissionDecision.Allowed, background.authorize(testAttempt("origin.example")))
        assertDenied(
            "redirect",
            SkipReason.NOT_ALLOWED,
            background.authorize(
                testAttempt(
                    "redirect.example",
                    role = ProbeAttemptRole.REDIRECT,
                ),
            ),
        )
        assertDenied(
            "bootstrap",
            SkipReason.NOT_ALLOWED,
            background.authorize(
                testAttempt(
                    "bootstrap.example",
                    protocol = ProbeProtocol.DNS_UDP,
                    targetKey = "DNS_UDP:bootstrap.example:53:example.com/1",
                    role = ProbeAttemptRole.DNS_BOOTSTRAP,
                ),
            ),
        )
        assertDenied(
            "disabled redirect",
            SkipReason.NOT_ALLOWED,
            background.authorize(
                testAttempt(
                    "disabled.example",
                    role = ProbeAttemptRole.REDIRECT,
                ),
            ),
        )
        assertDenied(
            "unverified redirect",
            SkipReason.NOT_ALLOWED,
            background.authorize(
                testAttempt(
                    "unverified.example",
                    role = ProbeAttemptRole.REDIRECT,
                ),
            ),
        )

        val manual = controller.scoped(target, ProbeMode.MANUAL)
        assertEquals(AdmissionDecision.Allowed, manual.authorize(testAttempt("redirect.example")))
        assertEquals(
            AdmissionDecision.Allowed,
            manual.authorize(
                testAttempt(
                    "bootstrap.example",
                    protocol = ProbeProtocol.DNS_UDP,
                    targetKey = "DNS_UDP:bootstrap.example:53:example.com/1",
                    role = ProbeAttemptRole.DNS_BOOTSTRAP,
                ),
            ),
        )
        assertDenied(
            "manual disabled",
            SkipReason.NOT_ALLOWED,
            manual.authorize(testAttempt("disabled.example")),
        )
        assertDenied(
            "manual unverified",
            SkipReason.NOT_ALLOWED,
            manual.authorize(testAttempt("unverified.example")),
        )
    }

    @Test
    fun systemDnsIsManualOnlyAndCannotInheritDisabledSitePolicy() = runBlocking {
        val source = BuiltInCatalogExecutionSource
        val controller = AdmissionController(store(), source, permissivePolicy())
        val systemAttempt = ProbeAttempt(
            targetKey = "DNS_SYSTEM:ya.ru/1",
            protocol = ProbeProtocol.DNS_SYSTEM,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = "ya.ru",
            infrastructureKey = "system-dns",
        )
        val systemIdentity = requireNotNull(source.policyFor(systemAttempt))
        assertEquals("system-dns", systemIdentity.admissionGroup)
        assertEquals(ProbeEndpointApproval.MANUAL_ONLY, systemIdentity.approval)
        val systemTarget = testTarget(
            systemIdentity,
            protocol = ProbeProtocol.DNS_SYSTEM,
            targetKey = systemAttempt.targetKey,
        )

        assertEquals(
            AdmissionDecision.Allowed,
            controller.authorizeExecution(systemTarget, ProbeMode.MANUAL),
        )
        assertDenied(
            "system dns background",
            SkipReason.NOT_ALLOWED,
            controller.authorizeExecution(systemTarget, ProbeMode.BACKGROUND),
        )
        assertDenied(
            "system dns background attempt",
            SkipReason.NOT_ALLOWED,
            controller.scoped(systemTarget, ProbeMode.BACKGROUND).authorize(systemAttempt),
        )

        val directIdentity = requireNotNull(
            source.policyFor(testAttempt("ya.ru")),
        )
        val directTarget = testTarget(
            directIdentity,
            protocol = directIdentity.allowedProtocols.first(),
            targetKey = directIdentity.allowedTargets.first(),
        )
        assertDenied(
            "direct disabled site",
            SkipReason.NOT_ALLOWED,
            controller.authorizeExecution(directTarget, ProbeMode.MANUAL),
        )

        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(systemTarget, ProbeMode.MANUAL).authorize(systemAttempt),
        )
    }

    @Test
    fun multiHopRunChecksTheGroupIntervalOnlyForItsFirstClaim() = runBlocking {
        val identity = testIdentity("multi.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val controller = AdmissionController(store(), index, AdmissionPolicy())
        val target = testTarget(identity)
        val primary = testAttempt("multi.example")
        val bootstrap = testAttempt(
            "multi.example",
            protocol = ProbeProtocol.DNS_SYSTEM,
            targetKey = "DNS_SYSTEM:multi.example/1",
            role = ProbeAttemptRole.DNS_BOOTSTRAP,
            infrastructureKey = "system-dns",
        )
        val transport = testAttempt(
            "multi.example",
            role = ProbeAttemptRole.TRANSPORT,
        )

        val run = controller.scoped(target, ProbeMode.MANUAL)
        assertEquals(AdmissionDecision.Allowed, run.authorize(primary))
        assertEquals(AdmissionDecision.Allowed, run.authorize(bootstrap))
        assertEquals(AdmissionDecision.Allowed, run.authorize(transport))

        val secondRun = controller.scoped(target, ProbeMode.MANUAL)
        assertDenied("second run", SkipReason.COOLDOWN, secondRun.authorize(primary))
    }

    @Test
    fun aDeniedHopDoesNotReleaseTheGroupsFirstClaim() = runBlocking {
        val limits = ProbeEndpointLimits(groupDailyLimit = 100, endpointDailyLimit = 1)
        val first = testIdentity("claim-a.example", group = "claim-group", limits = limits)
        val second = testIdentity("claim-b.example", group = "claim-group", limits = limits)
        val controller = AdmissionController(
            FileAdmissionStore(file()),
            MapPolicyIndex(mapOf(first.endpointKey to first, second.endpointKey to second)),
            AdmissionPolicy(),
        )
        val admission = controller.scoped(testTarget(first), ProbeMode.MANUAL)

        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(testAttempt(first.endpointKey)),
        )
        assertDenied(
            "endpoint budget",
            SkipReason.BUDGET,
            admission.authorize(testAttempt(first.endpointKey)),
        )
        // The denied second hop must not drop the first hop's group claim; otherwise this fresh
        // endpoint in the same group would be rejected by the 300 s interval instead of allowed.
        assertEquals(
            AdmissionDecision.Allowed,
            admission.authorize(testAttempt(second.endpointKey)),
        )
    }

    @Test
    fun systemDnsBootstrapDoesNotInheritTheResourceGroupInterval() = runBlocking {
        val store = store()
        val controller = AdmissionController(
            store,
            MapPolicyIndex(emptyMap()),
            AdmissionPolicy(),
        )
        val firstTarget = testTarget(testIdentity("first.example"))
        val secondTarget = testTarget(testIdentity("second.example"))
        val first = ProbeAttempt(
            targetKey = "DNS_SYSTEM:first.example/1",
            protocol = ProbeProtocol.DNS_SYSTEM,
            role = ProbeAttemptRole.DNS_BOOTSTRAP,
            endpointKey = "first.example",
            infrastructureKey = "system-dns",
        )
        val second = first.copy(
            targetKey = "DNS_SYSTEM:second.example/1",
            endpointKey = "second.example",
        )

        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(firstTarget, ProbeMode.MANUAL).authorize(first),
        )
        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(secondTarget, ProbeMode.MANUAL).authorize(second),
        )
        assertEquals(
            2,
            store.snapshot().count(groupAdmissionScope("system-dns"), Instant.MIN),
        )
    }

    @Test
    fun policyIndexFailureIsFailClosed() = runBlocking {
        val identity = testIdentity("throwing-index.example")
        val target = testTarget(identity)
        val throwing = ProbeEndpointPolicyIndex {
            throw IllegalStateException("controlled policy-index failure")
        }
        val controller = AdmissionController(store(), throwing, permissivePolicy())

        assertEquals(
            AdmissionDecision.Allowed,
            controller.authorizeExecution(target, ProbeMode.MANUAL),
        )
        assertDenied(
            "throwing index",
            SkipReason.NOT_ALLOWED,
            controller.scoped(target, ProbeMode.MANUAL)
                .authorize(testAttempt(identity.endpointKey)),
        )
    }

    @Test
    fun knownCatalogTargetWithAnUnknownHostIsFailClosed() = runBlocking {
        val source = BuiltInCatalogExecutionSource
        val catalogTarget = requireNotNull(source.target("google-public-dns-dot"))
        val initial = ProbeExecutionTarget(
            catalogTarget.identity,
            ProbeProtocol.DOT,
            catalogTarget.targetKey,
        )
        val spoofed = ProbeAttempt(
            targetKey = catalogTarget.targetKey,
            protocol = ProbeProtocol.DOT,
            role = ProbeAttemptRole.PRIMARY,
            endpointKey = "unknown.example",
            infrastructureKey = "unknown.example",
        )
        val controller = AdmissionController(store(), source, permissivePolicy())

        assertDenied(
            "catalog host mismatch",
            SkipReason.NOT_ALLOWED,
            controller.scoped(initial, ProbeMode.MANUAL).authorize(spoofed),
        )
    }

    @Test
    fun authorizeExecutionDoesNotConsumeQuota() = runBlocking {
        val store = store()
        val identity = testIdentity("eligibility.example")
        val index = MapPolicyIndex(mapOf(identity.endpointKey to identity))
        val controller = AdmissionController(store, index, permissivePolicy())
        val target = testTarget(identity)

        repeat(10) {
            assertEquals(
                AdmissionDecision.Allowed,
                controller.authorizeExecution(target, ProbeMode.MANUAL),
            )
        }
        assertTrue(store.snapshot().attempts.isEmpty())

        assertEquals(
            AdmissionDecision.Allowed,
            controller.scoped(target, ProbeMode.MANUAL).authorize(testAttempt(identity.endpointKey)),
        )
        assertEquals(1, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    @Test
    fun admissionPolicyNeverRaisesCatalogOrGlobalLimits() {
        val policy = AdmissionPolicy()
        val permissiveCatalog = testIdentity(
            "permissive.example",
            limits = ProbeEndpointLimits(
                endpointDailyLimit = 10_000,
                groupDailyLimit = 10_000,
            ),
        )
        val effective = policy.limitsFor(permissiveCatalog)
        assertEquals(288, effective.endpointDailyLimit)
        assertEquals(288, effective.groupDailyLimit)
        assertEquals(300, effective.groupMinimumInterval.inWholeSeconds)
        assertEquals(6, effective.globalPerMinute)
        assertEquals(1_000, effective.globalDailyLimit)

        val stricterCatalog = testIdentity(
            "stricter.example",
            limits = ProbeEndpointLimits(
                minimumInterval = 10.minutes,
                endpointDailyLimit = 4,
                groupDailyLimit = 12,
            ),
        )
        val stricter = policy.limitsFor(stricterCatalog)
        assertEquals(4, stricter.endpointDailyLimit)
        assertEquals(12, stricter.groupDailyLimit)
        assertEquals(600, stricter.groupMinimumInterval.inWholeSeconds)
    }

    private fun assertDenied(label: String, reason: SkipReason, decision: AdmissionDecision) {
        assertTrue("$label: $decision", decision is AdmissionDecision.Denied)
        assertEquals(label, reason, (decision as AdmissionDecision.Denied).reason)
    }
}
