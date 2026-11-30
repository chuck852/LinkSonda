package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.InconclusiveReason
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeContractViolation
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointResolver
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeRunRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProbeExecutionServiceTest {
    private val fixedNow = Instant.parse("2026-11-29T12:00:00Z")
    private val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)
    private val network = NetworkSnapshot(
        id = NetworkId("test-network"),
        capturedAt = fixedNow,
        transports = setOf(NetworkTransport.WIFI),
        ipFamilies = setOf(IpFamily.IPV4),
        validation = NetworkValidation.VALIDATED,
    )

    private val googleDns = dnsConfig("custom:google", "8.8.8.8", 53)
    private val wrongPortDns = dnsConfig("custom:google-other-port", "8.8.8.8", 5353)
    private val unknownHttp = httpConfig(
        "custom:status",
        "https://status.example/health/check?region=eu",
    )
    private val disabledHttp = httpConfig("custom:captive", "https://cp.cloudflare.com/")
    private val httpsToKnownResolver = httpConfig("custom:https-google", "https://8.8.8.8/")
    private val otherConfig = httpConfig("custom:other", "https://other.example/")

    @Test
    fun unsupportedRequestSkipsWithoutCapturingTheNetworkOrAdmission() {
        runBlocking {
            val snapshots = FakeSnapshots(network)
            val gate = FakeGate()
            val service = ProbeExecutionService(
                registry = ProbeRunnerRegistry(emptyMap()),
                captureNetwork = snapshots::capture,
                resolver = CatalogProbeEndpointResolver(),
                gate = gate,
                clock = clock,
            )

            val outcome = service.execute(googleDns, ProbeMode.MANUAL)

            val skipped = assertSkipped(outcome)
            assertEquals(SkipReason.UNSUPPORTED, skipped.reason)
            assertNull(outcome.network)
            assertEquals(0, snapshots.captures)
            assertEquals(0, gate.authorizeCalls.size)
        }
    }

    @Test
    fun missingNetworkSkipsBeforeAdmission() {
        runBlocking {
            val snapshots = FakeSnapshots(null)
            val gate = FakeGate()
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, snapshots = snapshots, gate = gate)

            val outcome = service.execute(unknownHttp, ProbeMode.MANUAL)

            val skipped = assertSkipped(outcome)
            assertEquals(SkipReason.NO_NETWORK, skipped.reason)
            assertNull(skipped.context.networkId)
            assertNull(outcome.network)
            assertEquals(1, snapshots.captures)
            assertEquals(0, gate.authorizeCalls.size)
            assertEquals(0, runner.calls)
        }
    }

    @Test
    fun changedSessionMakesCompletedObservationInconclusiveOnItsStartNetwork() = runBlocking {
        val snapshots = FakeSnapshots(network)
        val expected = completedResult(unknownHttp)
        val runner = FakeRunner { _, _ ->
            snapshots.isCurrent = false
            expected
        }

        val outcome = service(runner, snapshots = snapshots).execute(unknownHttp, ProbeMode.MANUAL)

        assertEquals(
            expected.copy(outcome = ProbeOutcome.Inconclusive(InconclusiveReason.NETWORK_CHANGED)),
            assertCompleted(outcome),
        )
        assertSame(network, outcome.network)
    }

    @Test
    fun scheduledSlotRequiresItsExpectedSessionBeforeAdmissionAndKeepsItsStartOnHandoff() = runBlocking {
        val snapshots = FakeSnapshots(network, statusId = "actual")
        val gate = FakeGate()
        val runner = FakeRunner { request, _ ->
            snapshots.isCurrent = false
            completedResult(request)
        }
        val gateway = service(runner, snapshots = snapshots, gate = gate)

        assertNull(gateway.executeInSession(unknownHttp, expectedSessionId = "old"))
        assertTrue(gate.authorizeCalls.isEmpty())
        assertEquals(0, runner.calls)

        val outcome = requireNotNull(gateway.executeInSession(unknownHttp, expectedSessionId = "actual"))
        assertEquals(ProbeMode.BACKGROUND, gate.authorizeCalls.single().second)
        assertEquals(InconclusiveReason.NETWORK_CHANGED, (assertCompleted(outcome).outcome as ProbeOutcome.Inconclusive).reason)
        assertEquals("actual", outcome.networkSessionId)
        assertSame(network, outcome.network)
    }

    @Test
    fun localPermissionDenialSkipsBeforeAdmissionAndRunner() = runBlocking {
        val config = dnsConfig("lan-dns", "192.168.1.53", 53)
        val gate = FakeGate()
        val runner = FakeRunner { request, _ -> completedResult(request) }
        val localAccess = ProbeLocalNetworkAccess { host, _, dnsPort ->
            host == "192.168.1.53" && dnsPort == 53
        }

        val execution = service(runner, gate = gate, localAccess = localAccess)
        assertEquals(SkipReason.PERMISSION_DENIED, execution.knownExecutionBlock(config))
        val outcome = execution.execute(config, ProbeMode.MANUAL)

        assertEquals(SkipReason.PERMISSION_DENIED, assertSkipped(outcome).reason)
        assertSame(network, outcome.network)
        assertEquals(0, gate.authorizeCalls.size)
        assertEquals(0, runner.calls)
    }

    @Test
    fun preflightAndExecutionRejectUnsupportedSystemDnsOptions() = runBlocking {
        val gate = FakeGate()
        val runner = FakeRunner { request, _ -> completedResult(request) }
        val execution = service(runner, gate = gate)
        val questions = listOf(
            ProbeRequest.SystemDns(DnsQuestion("example.test", 5), DnsExpectation(0, true)),
            ProbeRequest.SystemDns(DnsQuestion("example.test", 1), DnsExpectation(3, false)),
        )
        for (question in questions) {
            val config = ProbeConfig(ProbeId("system-dns"), "System DNS", question, 5.seconds)
            assertEquals(SkipReason.UNSUPPORTED, execution.knownExecutionBlock(config))
            assertEquals(SkipReason.UNSUPPORTED, assertSkipped(execution.execute(config, ProbeMode.MANUAL)).reason)
        }
        assertEquals(0, gate.authorizeCalls.size)
        assertEquals(0, runner.calls)
    }

    @Test
    fun disabledTargetIsDeniedAndNeverRuns() {
        runBlocking {
            val gate = FakeGate { _, _ ->
                AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
            }
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, gate = gate)

            val outcome = service.execute(disabledHttp, ProbeMode.MANUAL)

            val skipped = assertSkipped(outcome)
            assertEquals(SkipReason.NOT_ALLOWED, skipped.reason)
            assertSame(network, outcome.network)
            assertEquals(1, gate.authorizeCalls.size)
            assertEquals(
                ProbeEndpointApproval.DISABLED,
                gate.authorizeCalls.single().first.identity.approval,
            )
            assertEquals(0, gate.scopedCalls.size)
            assertEquals(0, runner.calls)
        }
    }

    @Test
    fun manualOnlyTargetIsDeniedForBackgroundExecution() {
        runBlocking {
            val nextAllowedAt = fixedNow.plusSeconds(300)
            val gate = FakeGate { target, mode ->
                if (target.identity.approval != ProbeEndpointApproval.BACKGROUND_APPROVED &&
                    mode == ProbeMode.BACKGROUND
                ) {
                    AdmissionDecision.Denied(SkipReason.NOT_ALLOWED, nextAllowedAt)
                } else {
                    AdmissionDecision.Allowed
                }
            }
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, gate = gate)

            val outcome = service.execute(googleDns, ProbeMode.BACKGROUND)

            val skipped = assertSkipped(outcome)
            assertEquals(SkipReason.NOT_ALLOWED, skipped.reason)
            assertEquals(nextAllowedAt, skipped.nextAllowedAt)
            assertSame(network, outcome.network)
            assertEquals(ProbeMode.BACKGROUND, gate.authorizeCalls.single().second)
            assertEquals(
                ProbeEndpointApproval.MANUAL_ONLY,
                gate.authorizeCalls.single().first.identity.approval,
            )
            assertEquals(0, runner.calls)
        }
    }

    @Test
    fun allowedResultIsReturnedUnchangedAndBoundToTheCapturedSnapshot() {
        runBlocking {
            val expected = completedResult(unknownHttp)
            val runner = FakeRunner { _, _ -> expected }
            val gate = FakeGate()
            val snapshots = FakeSnapshots(network)
            val service = service(runner, snapshots = snapshots, gate = gate)

            val outcome = service.execute(unknownHttp, ProbeMode.MANUAL)

            assertSame(expected, outcome.result)
            assertSame(network, outcome.network)
            assertEquals(1, snapshots.captures)
            assertEquals(unknownHttp, runner.lastRequest?.config)
            assertSame(network, runner.lastRequest?.network)
            assertEquals(ProbeMode.MANUAL, runner.lastRequest?.mode)
            assertSame(gate.admission, runner.lastAdmission)
        }
    }

    @Test
    fun knownCatalogTargetUsesTheCanonicalTargetKey() {
        runBlocking {
            val gate = FakeGate()
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, gate = gate)

            service.execute(googleDns, ProbeMode.MANUAL)

            val target = gate.authorizeCalls.single().first
            assertEquals("DNS_UDP:8.8.8.8:53/example.com/1", target.targetKey)
            assertEquals("google-public-dns", target.identity.admissionGroup)
            assertEquals(ProbeProtocol.DNS_UDP, target.protocol)
            assertTrue(target.targetKey in target.identity.allowedTargets)
        }
    }

    @Test
    fun unknownTargetUsesTheUserManualOnlyIdentity() {
        runBlocking {
            val gate = FakeGate()
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, gate = gate)

            service.execute(unknownHttp, ProbeMode.MANUAL)

            val target = gate.authorizeCalls.single().first
            assertEquals("HTTPS:GET:https://status.example/health/check?region=eu", target.targetKey)
            assertEquals("user:status.example", target.identity.admissionGroup)
            assertEquals("status.example", target.identity.endpointKey)
            assertEquals(ProbeEndpointApproval.MANUAL_ONLY, target.identity.approval)
            assertEquals(setOf(ProbeProtocol.HTTPS), target.identity.allowedProtocols)
            assertEquals(setOf(target.targetKey), target.identity.allowedTargets)
        }
    }

    @Test
    fun targetConstructionFailureSkipsWithNotAllowedInsteadOfThrowing() {
        runBlocking {
            val gate = FakeGate()
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(runner, gate = gate)

            listOf(wrongPortDns, httpsToKnownResolver).forEach { config ->
                val outcome = service.execute(config, ProbeMode.MANUAL)

                val skipped = assertSkipped(outcome)
                assertEquals(SkipReason.NOT_ALLOWED, skipped.reason)
                assertSame(network, outcome.network)
                assertEquals(network.id, skipped.context.networkId)
            }
            assertEquals(0, gate.authorizeCalls.size)
            assertEquals(0, runner.calls)
        }
    }

    @Test
    fun resolverFailureSkipsWithNotAllowedInsteadOfThrowing() {
        runBlocking {
            val gate = FakeGate()
            val runner = FakeRunner { request, _ -> completedResult(request) }
            val service = service(
                runner,
                gate = gate,
                resolver = ProbeEndpointResolver { throw IllegalArgumentException("no policy") },
            )

            val outcome = service.execute(unknownHttp, ProbeMode.MANUAL)

            assertEquals(SkipReason.NOT_ALLOWED, assertSkipped(outcome).reason)
            assertSame(network, outcome.network)
            assertEquals(0, gate.authorizeCalls.size)
            assertEquals(0, runner.calls)
        }
    }

    @Test
    fun duplicateInFlightTargetSkipsWithoutASecondAdmissionOrRun() {
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runner = FakeRunner { request, _ ->
                started.complete(Unit)
                release.await()
                completedResult(request)
            }
            val gate = FakeGate()
            val service = service(runner, gate = gate)

            val first = async {
                service.execute(unknownHttp, ProbeMode.MANUAL)
            }
            started.await()

            val duplicate = service.execute(unknownHttp, ProbeMode.MANUAL)

            val skipped = assertSkipped(duplicate)
            assertEquals(SkipReason.NOT_ALLOWED, skipped.reason)
            assertNull(skipped.nextAllowedAt)
            assertSame(network, duplicate.network)
            assertEquals(1, gate.authorizeCalls.size)
            assertEquals(1, gate.scopedCalls.size)
            assertEquals(1, runner.calls)

            release.complete(Unit)
            assertEquals(ProbeOutcome.Matched, assertCompleted(first.await()).outcome)
        }
    }

    @Test
    fun resultForAnotherProbeKeyIsAContractViolationAndRemovesInFlight() {
        runBlocking {
            var mismatch = true
            val runner = FakeRunner { request, _ ->
                if (mismatch) completedResult(otherConfig) else completedResult(request)
            }
            val service = service(runner)

            try {
                service.execute(unknownHttp, ProbeMode.MANUAL)
                fail("A result for another probe key must be rejected")
            } catch (expected: ProbeContractViolation) {
                assertTrue(expected.message.orEmpty().contains("probe"))
            }

            mismatch = false
            val outcome = service.execute(unknownHttp, ProbeMode.MANUAL)
            assertEquals(ProbeOutcome.Matched, assertCompleted(outcome).outcome)
            assertEquals(2, runner.calls)
        }
    }

    @Test
    fun resultForAnotherNetworkIsAContractViolation() {
        runBlocking {
            val runner = FakeRunner { request, _ ->
                completedResultForNetwork(request, NetworkId("other-network"))
            }
            val service = service(runner)

            try {
                service.execute(unknownHttp, ProbeMode.MANUAL)
                fail("A result for another network must be rejected")
            } catch (expected: ProbeContractViolation) {
                assertTrue(expected.message.orEmpty().contains("network"))
            }
        }
    }

    @Test
    fun cancellationPropagatesAndRemovesTheInFlightTarget() {
        runBlocking {
            val started = CompletableDeferred<Unit>()
            var hang = true
            val runner = FakeRunner { request, _ ->
                if (hang) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                completedResult(request)
            }
            val service = service(runner)
            var outcome: ProbeExecutionOutcome? = null

            val job = launch {
                outcome = service.execute(unknownHttp, ProbeMode.MANUAL)
            }
            started.await()
            job.cancel()
            job.join()

            assertTrue(job.isCancelled)
            assertNull(outcome)

            hang = false
            val rerun = service.execute(unknownHttp, ProbeMode.MANUAL)
            assertEquals(ProbeOutcome.Matched, assertCompleted(rerun).outcome)
            assertEquals(2, runner.calls)
        }
    }

    @Test
    fun runnerReceivesTheScopedAdmissionForEveryHop() {
        runBlocking {
            val attempt = ProbeAttempt(
                targetKey = "HTTPS:GET:https://status.example/health/check?region=eu",
                protocol = ProbeProtocol.HTTPS,
                role = ProbeAttemptRole.PRIMARY,
                endpointKey = "status.example",
                infrastructureKey = "status.example",
            )
            val gate = FakeGate()
            val runner = FakeRunner { request, admission ->
                assertSame(gate.admission, admission)
                assertEquals(AdmissionDecision.Allowed, admission.authorize(attempt))
                completedResult(request)
            }
            val service = service(runner, gate = gate)

            service.execute(unknownHttp, ProbeMode.MANUAL)

            assertEquals(1, gate.scopedCalls.size)
            assertSame(gate.admission, runner.lastAdmission)
            assertEquals(listOf(attempt), gate.hopAttempts)
        }
    }

    private fun service(
        runner: ProbeRunner,
        snapshots: FakeSnapshots = FakeSnapshots(network),
        gate: FakeGate = FakeGate(),
        resolver: ProbeEndpointResolver = CatalogProbeEndpointResolver(),
        localAccess: ProbeLocalNetworkAccess = ProbeLocalNetworkAccess(),
    ) = ProbeExecutionService(
        registry = ProbeRunnerRegistry(
            mapOf(
                ProbeRequest.TcpConnect::class to runner,
                ProbeRequest.TlsHandshake::class to runner,
                ProbeRequest.SystemDns::class to runner,
                ProbeRequest.DirectDns::class to runner,
                ProbeRequest.Http::class to runner,
                ProbeRequest.DnsOverHttps::class to runner,
                ProbeRequest.DnsOverTls::class to runner,
                ProbeRequest.IcmpEcho::class to runner,
            ),
        ),
        captureNetwork = snapshots::capture,
        resolver = resolver,
        gate = gate,
        clock = clock,
        localAccess = localAccess,
    )

    private fun dnsConfig(id: String, host: String, port: Int) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.DirectDns(
            resolver = SocketEndpoint(host, port),
            transport = DnsTransport.UDP,
            question = DnsQuestion("example.com", 1),
            expected = DnsExpectation(0, true),
        ),
        timeout = 5.seconds,
    )

    private fun httpConfig(id: String, url: String) = ProbeConfig(
        id = ProbeId(id),
        name = id,
        request = ProbeRequest.Http(
            url = URI(url),
            method = HttpMethod.GET,
            expected = HttpExpectation(200..299),
        ),
        timeout = 5.seconds,
    )

    private fun completedResult(
        config: ProbeConfig,
        networkId: NetworkId = network.id,
    ) = ProbeResult.Completed(
        context = ProbeContext(config.key, networkId),
        recordedAt = fixedNow,
        timing = ProbeTiming(elapsed = 20.milliseconds),
        outcome = ProbeOutcome.Matched,
    )

    private fun completedResult(request: ProbeRunRequest) = ProbeResult.Completed(
        context = request.context,
        recordedAt = fixedNow,
        timing = ProbeTiming(elapsed = 20.milliseconds),
        outcome = ProbeOutcome.Matched,
    )

    private fun completedResultForNetwork(request: ProbeRunRequest, networkId: NetworkId) =
        ProbeResult.Completed(
            context = ProbeContext(request.config.key, networkId),
            recordedAt = fixedNow,
            timing = ProbeTiming(elapsed = 20.milliseconds),
            outcome = ProbeOutcome.Matched,
        )

    private fun assertSkipped(outcome: ProbeExecutionOutcome): ProbeResult.Skipped =
        outcome.result as? ProbeResult.Skipped
            ?: error("Expected a skipped result, got ${outcome.result}")

    private fun assertCompleted(outcome: ProbeExecutionOutcome): ProbeResult.Completed =
        outcome.result as? ProbeResult.Completed
            ?: error("Expected a completed result, got ${outcome.result}")

    private class FakeSnapshots(private val snapshot: NetworkSnapshot?, private val statusId: String? = null) {
        var captures = 0
        var isCurrent = true

        fun capture(): ProbeNetworkSession? {
            captures++
            return snapshot?.let { ProbeNetworkSession(it, statusId) { isCurrent } }
        }
    }

    private class FakeGate(
        private val decide: (ProbeExecutionTarget, ProbeMode) -> AdmissionDecision =
            { _, _ -> AdmissionDecision.Allowed },
    ) : ProbeAdmissionGate {
        val authorizeCalls = mutableListOf<Pair<ProbeExecutionTarget, ProbeMode>>()
        val scopedCalls = mutableListOf<Pair<ProbeExecutionTarget, ProbeMode>>()
        val hopAttempts = mutableListOf<ProbeAttempt>()
        val admission = ProbeAdmission { attempt ->
            hopAttempts += attempt
            AdmissionDecision.Allowed
        }

        override suspend fun authorizeExecution(
            target: ProbeExecutionTarget,
            mode: ProbeMode,
        ): AdmissionDecision {
            authorizeCalls += target to mode
            return decide(target, mode)
        }

        override fun scoped(target: ProbeExecutionTarget, mode: ProbeMode): ProbeAdmission {
            scopedCalls += target to mode
            return admission
        }
    }

    private class FakeRunner(
        private val behavior: suspend (ProbeRunRequest, ProbeAdmission) -> ProbeResult,
    ) : ProbeRunner {
        var calls = 0
        var lastRequest: ProbeRunRequest? = null
        var lastAdmission: ProbeAdmission? = null

        override suspend fun run(request: ProbeRunRequest, admission: ProbeAdmission): ProbeResult {
            calls++
            lastRequest = request
            lastAdmission = admission
            return behavior(request, admission)
        }
    }
}
