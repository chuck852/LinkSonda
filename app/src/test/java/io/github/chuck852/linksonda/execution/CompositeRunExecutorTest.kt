package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.AlertThresholds
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeRunRecord
import io.github.chuck852.linksonda.domain.CompositeRunState
import io.github.chuck852.linksonda.domain.CompositeRunStore
import io.github.chuck852.linksonda.domain.DiagnosticFacts
import io.github.chuck852.linksonda.domain.DiagnosticInterruption
import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.DnsExpectation
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.FailureReason
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.MeasurementOrigin
import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.MonitoringSchedule
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import io.github.chuck852.linksonda.domain.NotificationSettings
import io.github.chuck852.linksonda.domain.Preset
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeGroup
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbePhase
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeTiming
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.SocketEndpoint
import io.github.chuck852.linksonda.domain.diagnosticVersion
import io.github.chuck852.linksonda.network.AdmissionSeries
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
import io.github.chuck852.linksonda.network.AdmissionStepBudget
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositeRunExecutorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val time = Instant.parse("2026-11-30T10:00:00Z")
    private val network = NetworkSnapshot(
        NetworkId("wifi"), time, setOf(NetworkTransport.WIFI), setOf(IpFamily.IPV4), NetworkValidation.VALIDATED,
    )
    private val question = DnsQuestion("example.com", 1)
    private val expected = DnsExpectation(0, true)
    private val system = config("system", ProbeRequest.SystemDns(question, expected))
    private val tls = config("tls", ProbeRequest.TlsHandshake(SocketEndpoint("ru.example.net", 443), "ru.example.net"))
    private val http = config("http", ProbeRequest.Http(URI("https://world.example.org/health"), HttpMethod.GET, HttpExpectation(200..200)))
    private val alternative = config(
        "alternative",
        ProbeRequest.DirectDns(SocketEndpoint("192.0.2.40", 53), DnsTransport.UDP, question, expected),
    )
    private val writes = mutableListOf<CompositeRunRecord>()

    @After
    fun cleanUp() = scope.cancel()

    @Test
    fun distinguishesBaselineReserveFromExpandedCoverageAndExplicitlyBoundsOmissions() {
        val extra = config("extra", ProbeRequest.TcpConnect(SocketEndpoint("additional.example.org", 443)))
        val disabled = config("disabled", ProbeRequest.TcpConnect(SocketEndpoint("192.0.2.2", 443)))
        val profile = profile(listOf(system, tls, http, alternative, extra, disabled))
            .copy(disabledProbeIds = setOf(disabled.id))

        val basic = prepareCompositeRun(profile, CompositeRunMode.BASIC, emptyList(), listOf("Missing"))
        assertEquals(listOf(system.key, tls.key, http.key), basic.steps.map { it.config.key })
        assertEquals(alternative.key, basic.refinement?.step?.config?.key)
        assertEquals(6, basic.plan.cost.attempts)
        assertEquals(1, basic.plan.cost.refinementAttempts)
        assertEquals(2, basic.plan.cost.bootstrapAttempts)
        assertEquals(0, basic.plan.cost.redirectAttempts)
        assertEquals(0, basic.plan.cost.fallbackAttempts)
        assertEquals(20_000L, basic.plan.cost.timeoutMillis)
        assertEquals(131_346L, basic.plan.cost.payloadBytes)
        assertEquals(listOf("Missing"), basic.plan.missingGroups)
        assertEquals(
            mapOf(
                alternative.key to CompositeOmission.CONDITION_NOT_MET,
                extra.key to CompositeOmission.EXTENDED_ONLY,
                disabled.key to CompositeOmission.DISABLED,
            ),
            basic.unmeasured.associate { it.key to it.reason },
        )
        assertEquals(setOf(system.key, tls.key, http.key), basic.plan.components.filter { it.networkControl }.map { it.key }.toSet())

        val expanded = prepareCompositeRun(profile, CompositeRunMode.EXTENDED, emptyList(), emptyList())
        assertEquals(listOf(system.key, tls.key, http.key, alternative.key), expanded.steps.map { it.config.key })
        assertEquals(0, expanded.plan.cost.refinementAttempts)
        assertEquals(6, expanded.plan.cost.attempts)
        assertEquals(
            mapOf(disabled.key to CompositeOmission.DISABLED, extra.key to CompositeOmission.PLAN_LIMIT),
            expanded.unmeasured.associate { it.key to it.reason },
        )
    }

    @Test
    fun singleFailingSystemLookupAllowsOneConfiguredAlternativeInSameSeries() = runBlocking {
        val keys = mutableListOf<ProbeId>()
        val series = mutableListOf<String>()
        val state = executor { probe, session ->
            keys += probe.id
            val context = currentCoroutineContext()
            val admission = checkNotNull(context[AdmissionSeries])
            series += admission.id
            assertEquals(AdmissionSeriesKind.MANUAL_RUN, admission.kind)
            assertEquals(if (probe == tls || probe == http) 2 else 1, context[AdmissionStepBudget]?.maxAttempts)
            if (probe == system) {
                completed(probe, session, ProbeOutcome.Failed(FailureReason.DNS), mapOf(ProbePhase.DNS to 10.milliseconds))
            } else {
                completed(probe, session)
            }
        }
        assertTrue(state.start(profile()))
        val record = state.awaitFinished()
        assertEquals(CompositeRunState.COMPLETED, record.state)
        assertEquals(listOf(system.id, tls.id, http.id, alternative.id), keys)
        assertEquals(1, series.toSet().size)
        assertEquals(listOf(CompositeRunState.RUNNING, CompositeRunState.COMPLETED), writes.map { it.state })
        assertTrue(record.unmeasured.isEmpty())
    }

    @Test
    fun offlineResultDoesNotRunTheAlternative() = runBlocking {
        val calls = mutableListOf<ProbeId>()
        val state = executor(snapshot = null) { probe, session ->
            calls += probe.id
            skipped(probe, session, SkipReason.NO_NETWORK)
        }
        assertTrue(state.start(profile()))
        val record = state.awaitFinished()
        assertEquals(CompositeRunState.COMPLETED, record.state)
        assertEquals(listOf(system.id, tls.id, http.id), calls)
        assertEquals(CompositeOmission.CONDITION_NOT_MET, record.unmeasured.single().reason)
    }

    @Test
    fun timeoutWithoutObservedDnsStageDoesNotRunTheAlternative() = runBlocking {
        val calls = mutableListOf<ProbeId>()
        val state = executor { probe, session ->
            calls += probe.id
            val outcome = if (probe == system) ProbeOutcome.Failed(FailureReason.TIMEOUT) else ProbeOutcome.Matched
            completed(probe, session, outcome)
        }
        assertTrue(state.start(profile()))
        val record = state.awaitFinished()
        assertEquals(listOf(system.id, tls.id, http.id), calls)
        assertEquals(CompositeOmission.CONDITION_NOT_MET, record.unmeasured.single().reason)
    }

    @Test
    fun editsDuringExecutionLeaveTheRunningSnapshotAndFactsUnchanged() = runBlocking {
        val incoming = mutableListOf(system, tls, http, alternative)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val observed = mutableListOf<ProbeConfig>()
        val state = executor { probe, session ->
            observed += probe
            if (probe == system) {
                entered.complete(Unit)
                resume.await()
            }
            completed(probe, session)
        }
        assertTrue(state.start(profile(incoming)))
        entered.await()
        assertFalse(state.start(profile(incoming)))
        incoming[1] = tls.update(request = ProbeRequest.TcpConnect(SocketEndpoint("192.0.2.12", 443)))
        resume.complete(Unit)
        val record = state.awaitFinished()
        assertEquals(listOf(system, tls, http), observed)
        assertTrue(record.plan.components.any { it.key == tls.key })
        assertFalse(record.plan.components.any { it.key == incoming[1].key })
    }

    @Test
    fun cancellationFinalizesHeaderAndNeverStartsRemainingChecks() = runBlocking {
        val calls = mutableListOf<ProbeId>()
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val state = executor { probe, session ->
            calls += probe.id
            if (probe == tls) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    released.complete(Unit)
                }
            }
            completed(probe, session)
        }
        assertTrue(state.start(profile()))
        entered.await()
        state.cancel()
        val record = state.awaitFinished()
        assertTrue(released.isCompleted)
        assertEquals(listOf(system.id, tls.id), calls)
        assertEquals(CompositeRunState.CANCELLED, record.state)
        assertEquals(
            mapOf(tls.key to CompositeOmission.CANCELLED, http.key to CompositeOmission.CANCELLED, alternative.key to CompositeOmission.CANCELLED),
            record.unmeasured.associate { it.key to it.reason },
        )
        assertEquals(record, writes.last())
    }

    @Test
    fun networkHandoffStopsLaterStepsInTheOriginalSnapshot() = runBlocking {
        val calls = mutableListOf<ProbeId>()
        val state = executor { probe, session ->
            calls += probe.id
            skipped(probe, session, SkipReason.CANCELLED, DiagnosticInterruption.NETWORK_CHANGED)
        }
        assertTrue(state.start(profile()))
        val record = state.awaitFinished()
        assertEquals(listOf(system.id), calls)
        assertEquals(CompositeRunState.NETWORK_CHANGED, record.state)
        assertEquals(network, record.session.network)
        assertEquals(
            setOf(tls.key, http.key, alternative.key),
            record.unmeasured.filter { it.reason == CompositeOmission.NETWORK_CHANGED }.map { it.key }.toSet(),
        )
    }

    @Test
    fun remoteControlChannelFailureCannotBecomeAndroidNetworkStatus() = runBlocking {
        val point = MeasurementPoint(MeasurementOrigin.SSH_HOST, "modeled-vps")
        val calls = mutableListOf<ProbeId>()
        val state = executor(snapshot = null, point = point) { probe, session ->
            calls += probe.id
            skipped(probe, session, SkipReason.CANCELLED, DiagnosticInterruption.CONTROL_CHANNEL_LOST)
        }
        assertTrue(state.start(profile(), CompositeRunMode.EXTENDED))
        val record = state.awaitFinished()
        assertEquals(point, record.session.point)
        assertEquals(listOf(system.id), calls)
        assertEquals(CompositeRunState.INTERRUPTED, record.state)
        assertTrue(record.unmeasured.all { it.reason == CompositeOmission.EXECUTOR_LOST })
    }

    private fun executor(
        snapshot: NetworkSnapshot? = network,
        point: MeasurementPoint = MeasurementPoint(MeasurementOrigin.ANDROID, "phone"),
        execute: suspend (ProbeConfig, DiagnosticSession) -> ProbeResult,
    ) = CompositeRunExecutor(
        scope = scope,
        store = object : CompositeRunStore {
            override suspend fun save(record: CompositeRunRecord) { writes += record }
        },
        openSession = { profile ->
            DiagnosticSession(
                "test-session",
                time,
                point,
                profile.id,
                profile.diagnosticVersion(),
                "test-catalog",
                snapshot,
                snapshot?.let { "wifi-epoch" },
                ProbeMode.MANUAL,
            )
        },
        executeProbe = { _, probe, session -> execute(probe, session) },
        clock = Clock.fixed(time, ZoneOffset.UTC),
    )

    private suspend fun CompositeRunExecutor.awaitFinished(): CompositeRunRecord =
        withTimeout(2_000) { checkNotNull(active.first { it != null && it.state != CompositeRunState.RUNNING }) }

    private fun profile(probes: List<ProbeConfig> = listOf(system, tls, http, alternative)) = MonitoringProfile(
        id = ProfileId("profile"),
        name = "Composite",
        preset = Preset("preset", "Composite", probes),
        groups = probes.map { ProbeGroup(it.name, setOf(it.id)) },
        schedule = MonitoringSchedule(5.minutes, 1),
        thresholds = AlertThresholds(3, 2),
        notifications = NotificationSettings(false),
        networkControlProbeIds = probes.take(3).map { it.id }.toSet(),
        extendedProbeIds = probes.drop(3).map { it.id }.toSet(),
    )

    private fun config(id: String, request: ProbeRequest) = ProbeConfig(ProbeId(id), id, request, 5.seconds)

    private fun completed(
        probe: ProbeConfig,
        session: DiagnosticSession,
        outcome: ProbeOutcome = ProbeOutcome.Matched,
        phases: Map<ProbePhase, kotlin.time.Duration> = emptyMap(),
    ) = ProbeResult.Completed(
        context = ProbeContext(probe.key, session.network?.id),
        recordedAt = time,
        timing = ProbeTiming(10.milliseconds, phases),
        outcome = outcome,
        networkAtRun = session.network,
        executionMode = ProbeMode.MANUAL,
        diagnosticSession = session,
    )

    private fun skipped(
        probe: ProbeConfig,
        session: DiagnosticSession,
        reason: SkipReason,
        interruption: DiagnosticInterruption? = null,
    ) = ProbeResult.Skipped(
        context = ProbeContext(probe.key, session.network?.id),
        recordedAt = time,
        reason = reason,
        diagnosticSession = session,
        diagnosticFacts = DiagnosticFacts(interruption = interruption),
    )
}
