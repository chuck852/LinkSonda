package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.network.AdmissionController
import io.github.chuck852.linksonda.network.AdmissionSeries
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
import io.github.chuck852.linksonda.network.AdmissionStepBudget
import io.github.chuck852.linksonda.network.CatalogProbeEndpointResolver
import io.github.chuck852.linksonda.network.FileAdmissionStore
import io.github.chuck852.linksonda.network.MAX_DNS_PAYLOAD_BYTES
import io.github.chuck852.linksonda.network.ProbeTargetKey
import io.github.chuck852.linksonda.network.scoped
import io.github.chuck852.linksonda.network.verifyOperation
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompositeAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source = BuiltInCatalogExecutionSource

    @Test
    fun dohBootstrapAndTransportShareTheCapturedStepCapAndTheLedger() = runBlocking {
        val store = store()
        val gate = gate(store)
        val series = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)
        val doh = target("google-public-dns-doh")
        val step = withContext(series + AdmissionStepBudget(2, MAX_DNS_PAYLOAD_BYTES.toLong())) {
            gate.scoped(doh, ProbeMode.MANUAL, series)
        }
        // The HTTP/DoH bridge authorizes on a worker, without the caller's coroutine context.
        withContext(Dispatchers.IO) {
            assertEquals(AdmissionDecision.Allowed, step.verifyOperation(doh.attempt()))
            assertEquals(AdmissionDecision.Allowed, step.authorize(doh.bootstrap()))
            assertEquals(AdmissionDecision.Allowed, step.authorize(doh.attempt(ProbeAttemptRole.TRANSPORT)))
            assertEquals(AdmissionDecision.Denied(SkipReason.BUDGET), step.authorize(doh.bootstrap()))
        }
        val selectel = target("selectel-speedtest-tls")
        val otherStep = withContext(series + AdmissionStepBudget(2, 0L)) {
            gate.scoped(selectel, ProbeMode.MANUAL, series)
        }
        assertEquals(AdmissionDecision.Allowed, otherStep.authorize(selectel.bootstrap()))
        assertEquals(AdmissionDecision.Allowed, otherStep.authorize(selectel.attempt()))
        val ledger = store.snapshot()
        assertEquals(4, ledger.reservations.size)
        assertEquals(setOf(series.id), ledger.reservations.map { it.seriesId }.toSet())
        assertEquals(MAX_DNS_PAYLOAD_BYTES, ledger.reservations.sumOf { it.reservedPayloadBytes })
    }

    @Test
    fun payloadCapCannotBeBypassedBeforeTheAttemptCap() = runBlocking {
        val store = store()
        val gate = gate(store)
        val series = AdmissionSeries(AdmissionSeriesKind.MANUAL_RUN)
        val doh = target("google-public-dns-doh")
        val step = withContext(series + AdmissionStepBudget(2, MAX_DNS_PAYLOAD_BYTES.toLong() - 1)) {
            gate.scoped(doh, ProbeMode.MANUAL, series)
        }
        assertEquals(AdmissionDecision.Allowed, step.authorize(doh.bootstrap()))
        assertEquals(AdmissionDecision.Denied(SkipReason.BUDGET), step.authorize(doh.attempt(ProbeAttemptRole.TRANSPORT)))
        assertEquals(1, store.snapshot().reservations.size)
    }

    @Test
    fun qualifiedGitHubOperationCannotFollowRedirectsDuringAnOrdinaryRetry() = runBlocking {
        val store = store()
        val gate = gate(store)
        val github = target("github-zen-https")
        val step: ProbeAdmission = gate.scoped(github, ProbeMode.MANUAL)
        assertEquals(AdmissionDecision.Allowed, step.verifyOperation(github.attempt()))
        val redirected = github.attempt(ProbeAttemptRole.REDIRECT).copy(
            targetKey = "HTTPS:GET:https://other.example.org:443/path",
            endpointKey = "other.example.org",
            infrastructureKey = "other.example.org",
        )
        assertEquals(AdmissionDecision.Denied(SkipReason.NOT_ALLOWED), step.verifyOperation(redirected))
        assertEquals(AdmissionDecision.Denied(SkipReason.NOT_ALLOWED), step.authorize(redirected))
        assertEquals(0, store.snapshot().reservations.size)
    }

    private fun store() = FileAdmissionStore(temporary.root.resolve("admission.json"))

    private fun gate(store: FileAdmissionStore) = AdmissionController(
        store, source, clock = Clock.fixed(Instant.parse("2026-11-30T09:00:00Z"), ZoneOffset.UTC),
    )

    private fun target(id: String): ProbeExecutionTarget {
        val entry = requireNotNull(source.target(id))
        val config = requireNotNull(entry.config)
        val endpoint = CatalogProbeEndpointResolver().resolve(config)
        return ProbeExecutionTarget(endpoint.identity, ProbeProtocol.valueOf(entry.protocol), endpoint.targetKey)
    }

    private fun ProbeExecutionTarget.attempt(role: ProbeAttemptRole = ProbeAttemptRole.PRIMARY) =
        ProbeAttempt(targetKey, protocol, role, identity.endpointKey, identity.infrastructureKey)

    private fun ProbeExecutionTarget.bootstrap(): ProbeAttempt {
        val host = identity.endpointKey
        return ProbeAttempt(ProbeTargetKey.dnsBootstrap(host), ProbeProtocol.DNS_SYSTEM, ProbeAttemptRole.DNS_BOOTSTRAP, host, "system-dns")
    }
}
