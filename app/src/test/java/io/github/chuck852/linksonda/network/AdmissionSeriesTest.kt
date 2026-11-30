package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.HttpExpectation
import io.github.chuck852.linksonda.domain.HttpMethod
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import java.net.URI
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdmissionSeriesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val start = Instant.parse("2026-11-30T09:00:00Z")
    private val clock = MutableClock(start)
    private val resolver = CatalogProbeEndpointResolver()
    private val file get() = temporary.root.resolve("admission.json")

    @Test
    fun oneSeriesCanCompareFourTransportsAndStillCostsSixOutboundAttempts() = runBlocking {
        val store = FileAdmissionStore(file)
        val gate = gate(store)
        val series = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)
        val (udp, tcp, doh, dot) = comparison().map(::target)

        for (item in listOf(udp, tcp, doh, dot)) {
            assertEquals(AdmissionDecision.Allowed, gate.authorizeInSeries(item, ProbeMode.MANUAL, series))
            val scoped = gate.scopedInSeries(item, ProbeMode.MANUAL, series)
            if (item.protocol == ProbeProtocol.DOH || item.protocol == ProbeProtocol.DOT) {
                assertEquals(AdmissionDecision.Allowed, scoped.verifyOperation(attempt(item)))
                assertEquals(AdmissionDecision.Allowed, scoped.authorize(bootstrap(item)))
                assertEquals(AdmissionDecision.Allowed, scoped.authorize(attempt(item, ProbeAttemptRole.TRANSPORT)))
            } else {
                assertEquals(AdmissionDecision.Allowed, scoped.authorize(attempt(item)))
            }
        }

        val ledger = store.snapshot()
        assertEquals(6, ledger.count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
        assertEquals(4, ledger.count(groupAdmissionScope("google-public-dns"), Instant.MIN))
        assertEquals(2, ledger.count(groupAdmissionScope("system-dns"), Instant.MIN))
        assertEquals(setOf(series.id), ledger.reservations.map(AdmissionReservation::seriesId).toSet())
        assertEquals(4 * 65_810, ledger.reservations.sumOf(AdmissionReservation::reservedPayloadBytes))
        assertEquals(
            AdmissionDecision.Denied(SkipReason.BUDGET, start.plusSeconds(60)),
            gate.authorizeInSeries(udp, ProbeMode.MANUAL, series),
        )

        clock.current = start.plusSeconds(61)
        val reopened = gate(FileAdmissionStore(file))
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, start.plusSeconds(300)),
            reopened.authorizeInSeries(udp, ProbeMode.MANUAL, AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)),
        )
        clock.current = start.plusSeconds(300)
        assertEquals(
            AdmissionDecision.Allowed,
            reopened.authorizeInSeries(udp, ProbeMode.MANUAL, AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)),
        )
    }

    @Test
    fun retryAfterAppliesEvenWithinTheSameSeriesAndAfterRestart() = runBlocking {
        val gate = gate(FileAdmissionStore(file))
        val series = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)
        val (udp, _, doh) = comparison().map(::target)
        val scoped = gate.scopedInSeries(doh, ProbeMode.MANUAL, series)
        assertEquals(AdmissionDecision.Allowed, scoped.verifyOperation(attempt(doh)))
        assertEquals(AdmissionDecision.Allowed, scoped.authorize(attempt(doh, ProbeAttemptRole.TRANSPORT)))
        val until = start.plusSeconds(24 * 60 * 60L)
        scoped.reportRestriction(attempt(doh), RestrictionReason.RATE_LIMITED, until)

        val expected = AdmissionDecision.Denied(SkipReason.COOLDOWN, until)
        assertEquals(expected, gate.authorizeInSeries(udp, ProbeMode.MANUAL, series))
        val reopened = gate(FileAdmissionStore(file))
        assertEquals(expected, reopened.assess(comparison().first(), ProbeMode.MANUAL, resolver).decision)
    }

    @Test
    fun observedRetryAfterSurvivesCancellationWhileWaitingForTheLedger() = runBlocking {
        val persisted = FileAdmissionStore(file)
        val updating = CompletableDeferred<Unit>()
        val resumeWrite = CompletableDeferred<Unit>()
        val blocked = object : AdmissionStore by persisted {
            override suspend fun <T> update(transform: (AdmissionSnapshot) -> AdmissionUpdate<T>): T {
                updating.complete(Unit)
                resumeWrite.await()
                return persisted.update(transform)
            }
        }
        val (udp, _, doh) = comparison().map(::target)
        val until = start.plusSeconds(1_800)
        val reporting = launch {
            gate(blocked).reportRestriction(attempt(doh), RestrictionReason.RATE_LIMITED, until)
        }
        withTimeout(2.seconds) {
            updating.await()
            reporting.cancel()
            resumeWrite.complete(Unit)
            reporting.join()
        }

        val reopened = gate(FileAdmissionStore(file))
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, until),
            reopened.authorizeInSeries(udp, ProbeMode.MANUAL, AdmissionSeries(AdmissionSeriesKind.REFINEMENT)),
        )
    }

    @Test
    fun preflightAndGateAgreeOnDnsEditsAndMode() = runBlocking {
        val gate = gate(FileAdmissionStore(file))
        val config = comparison().first()
        val target = target(config)
        val manual = gate.assess(config, ProbeMode.MANUAL, resolver)
        assertEquals(300.seconds, manual.effectiveInterval)
        assertTrue(manual.operationQualified)
        assertEquals(AdmissionDecision.Allowed, manual.decision)
        assertEquals(
            manual.decision,
            gate.authorizeInSeries(target, ProbeMode.MANUAL, AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)),
        )

        val periodic = gate.assess(config, ProbeMode.BACKGROUND, resolver)
        assertTrue(periodic.operationQualified)
        assertEquals(AdmissionDecision.Denied(SkipReason.NOT_ALLOWED), periodic.decision)
        assertEquals(
            periodic.decision,
            gate.authorizeInSeries(target, ProbeMode.BACKGROUND, AdmissionSeries(AdmissionSeriesKind.PERIODIC)),
        )

        val unsupported = config.update(request =
            (config.request as ProbeRequest.DirectDns).copy(question = DnsQuestion("example.org", 255)))
        val unqualified = gate.assess(unsupported, ProbeMode.MANUAL, resolver)
        assertFalse(unqualified.operationQualified)
        assertEquals(AdmissionDecision.Denied(SkipReason.NOT_ALLOWED), unqualified.decision)
    }

    @Test
    fun aRefinementHasItsOwnAttemptAndElapsedLimits() = runBlocking {
        val store = FileAdmissionStore(file)
        val gate = gate(store)
        val elapsed = TestTimeSource()
        val refinement = AdmissionSeries(AdmissionSeriesKind.REFINEMENT, elapsed)
        val operations = comparison().map(::target)
        operations.take(2).forEach { item ->
            val scoped = gate.scopedInSeries(item, ProbeMode.MANUAL, refinement)
            assertEquals(AdmissionDecision.Allowed, scoped.authorize(attempt(item)))
        }
        val exhausted = AdmissionDecision.Denied(SkipReason.BUDGET)
        assertEquals(exhausted, gate.authorizeInSeries(operations.last(), ProbeMode.MANUAL, refinement))
        assertEquals(2, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))

        val item = operations.last()
        val scoped = gate.scopedInSeries(item, ProbeMode.MANUAL, refinement)
        assertEquals(AdmissionDecision.Allowed, scoped.authorize(bootstrap(item)))
        assertEquals(exhausted, scoped.authorize(bootstrap(item)))
        assertEquals(3, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))

        val expired = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN, elapsed)
        elapsed += expired.kind.maxDuration
        val expiredTarget = target(userHttps())
        val timedOut = gate.scopedInSeries(expiredTarget, ProbeMode.MANUAL, expired)
        assertEquals(exhausted, timedOut.authorize(attempt(expiredTarget)))
        assertEquals(3, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
    }

    @Test
    fun operationCheckAndTransportCountOnceAndObservedPayloadSurvivesRestart() = runBlocking {
        val target = target(userHttps())
        val store = FileAdmissionStore(file)
        val gate = gate(store) { it.targetKey == target.targetKey }
        val series = AdmissionSeries(AdmissionSeriesKind.PERIODIC)
        val scope = gate.scopedInSeries(target, ProbeMode.BACKGROUND, series)
        val allowed = AdmissionDecision.Allowed
        assertEquals(allowed, scope.verifyOperation(attempt(target)))
        assertEquals(0, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
        assertEquals(allowed, scope.authorize(bootstrap(target)))
        assertEquals(allowed, scope.authorize(attempt(target, ProbeAttemptRole.TRANSPORT)))
        assertEquals(allowed, scope.authorize(attempt(target, ProbeAttemptRole.TRANSPORT)))
        assertEquals(
            AdmissionDecision.Denied(SkipReason.BUDGET),
            scope.authorize(attempt(target, ProbeAttemptRole.TRANSPORT)),
        )
        assertEquals(
            AdmissionDecision.Denied(SkipReason.NOT_ALLOWED),
            scope.verifyOperation(attempt(target, ProbeAttemptRole.REDIRECT)),
        )
        scope.recordTransfer(null, 128)
        scope.recordTransfer(null, 128)

        val restarted = FileAdmissionStore(file).snapshot()
        assertEquals(3, restarted.count(GLOBAL_ADMISSION_SCOPE, Instant.MIN))
        val observation = restarted.transfers.values.single()
        assertEquals(null, observation.sentBytes)
        assertEquals(128L, observation.receivedBytes)
    }

    private fun comparison(): List<ProbeConfig> {
        val source = BuiltInCatalogExecutionSource
        val udp = requireNotNull(source.target("google-public-dns-udp")?.config)
        val doh = requireNotNull(source.target("google-public-dns-doh")?.config)
        val dot = requireNotNull(source.target("google-public-dns-dot")?.config)
        val question = DnsQuestion("example.org", 28)
        val direct = (udp.request as ProbeRequest.DirectDns).copy(question = question)
        return listOf(
            udp.update(request = direct),
            udp.update(request = direct.copy(transport = DnsTransport.TCP)),
            doh.update(request = (doh.request as ProbeRequest.DnsOverHttps).copy(question = question)),
            dot.update(request = (dot.request as ProbeRequest.DnsOverTls).copy(question = question)),
        )
    }

    private fun userHttps() = ProbeConfig(
        ProbeId("owner:test"), "Owned check",
        ProbeRequest.Http(URI("https://owner.test/health"), HttpMethod.GET, HttpExpectation(200..299)),
        5.seconds,
    )

    private fun target(config: ProbeConfig): ProbeExecutionTarget {
        val endpoint = resolver.resolve(config)
        return ProbeExecutionTarget(endpoint.identity, config.request.protocol(), endpoint.targetKey)
    }

    private fun attempt(target: ProbeExecutionTarget, role: ProbeAttemptRole = ProbeAttemptRole.PRIMARY) =
        ProbeAttempt(target.targetKey, target.protocol, role, target.identity.endpointKey, target.identity.infrastructureKey)

    private fun bootstrap(target: ProbeExecutionTarget): ProbeAttempt {
        val host = target.identity.endpointKey
        return ProbeAttempt(ProbeTargetKey.dnsBootstrap(host), ProbeProtocol.DNS_SYSTEM, ProbeAttemptRole.DNS_BOOTSTRAP, host, "system-dns")
    }

    private fun gate(store: AdmissionStore, approved: (ProbeExecutionTarget) -> Boolean = { false }) =
        AdmissionController(store, BuiltInCatalogExecutionSource, clock = clock, userHttpsApproved = approved)
}
