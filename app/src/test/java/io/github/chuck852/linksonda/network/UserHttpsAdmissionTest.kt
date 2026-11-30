package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserHttpsAdmissionTest {
    @get:Rule val temp = TemporaryFolder()
    private val start = Instant.parse("2026-11-29T12:00:00Z")
    private val clock = MutableClock(start)
    private val original = target("https://owner.example.test/health")
    private val approvedKeys = mutableSetOf(original.targetKey)
    private val file get() = temp.root.resolve("admission.json")

    @Test
    fun onlyTheApprovedOriginCanBootstrapDnsAndUseItsTransport() = runBlocking {
        val store = FileAdmissionStore(file)
        val gate = gate(store)
        val scope = gate.scoped(original, ProbeMode.BACKGROUND)
        val primary = attempt(original)
        val dns = bootstrap(original.identity.endpointKey)
        val other = target("https://another.example.test/health")
        approvedKeys += other.targetKey
        assertEquals(AdmissionDecision.Allowed, gate.authorizeExecution(original, ProbeMode.BACKGROUND))
        assertEquals(notAllowed, scope.authorize(dns))
        assertEquals(AdmissionDecision.Allowed, scope.authorize(primary))
        assertEquals(notAllowed, scope.authorize(attempt(other, ProbeAttemptRole.REDIRECT)))
        assertEquals(notAllowed, scope.authorize(attempt(other, ProbeAttemptRole.TRANSPORT)))
        assertEquals(notAllowed, scope.authorize(bootstrap(other.identity.endpointKey)))
        assertEquals(notAllowed, scope.authorize(dns.copy(targetKey = "${dns.targetKey}/1")))
        assertEquals(notAllowed, scope.authorize(dns.copy(role = ProbeAttemptRole.PRIMARY)))
        assertEquals(notAllowed, scope.authorize(dns.copy(infrastructureKey = original.identity.endpointKey)))
        assertEquals(notAllowed, gate.scoped(other, ProbeMode.BACKGROUND).authorize(dns))
        assertEquals(AdmissionDecision.Allowed, scope.authorize(dns))
        assertEquals(AdmissionDecision.Allowed, scope.authorize(attempt(original, ProbeAttemptRole.TRANSPORT)))
        assertEquals(3, store.snapshot().count(GLOBAL_ADMISSION_SCOPE, start.minusSeconds(1)))
        assertEquals(1, store.snapshot().count(groupAdmissionScope("system-dns"), start.minusSeconds(1)))
        assertEquals(3, store.snapshot().count(endpointAdmissionScope(original.identity.endpointKey), start.minusSeconds(1)))
    }

    @Test
    fun revocationWhileQueuedForTheLedgerBlocksBootstrapAndTheNextTransport() = runBlocking {
        val disk = FileAdmissionStore(file)
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val store = object : AdmissionStore by disk {
            override suspend fun <T> update(transform: (AdmissionSnapshot) -> AdmissionUpdate<T>): T {
                if (holdUpdate) {
                    waiting.complete(Unit)
                    resume.await()
                }
                return disk.update(transform)
            }

            var holdUpdate = false
        }
        val scope = gate(store).scoped(original, ProbeMode.BACKGROUND)
        val primary = attempt(original)
        assertEquals(AdmissionDecision.Allowed, scope.authorize(primary))
        store.holdUpdate = true
        val queued = async { scope.authorize(bootstrap(original.identity.endpointKey)) }
        waiting.await()
        approvedKeys.clear()
        resume.complete(Unit)
        assertEquals(notAllowed, queued.await())
        assertEquals(notAllowed, scope.authorize(primary.copy(role = ProbeAttemptRole.TRANSPORT)))
        assertEquals(notAllowed, scope.authorize(primary))
        assertEquals(1, disk.snapshot().count(GLOBAL_ADMISSION_SCOPE, start.minusSeconds(1)))
        clock.current = start.plusSeconds(300)
        assertEquals(AdmissionDecision.Allowed, gate(disk).scoped(original, ProbeMode.MANUAL).authorize(primary))
    }

    @Test
    fun catalogRestrictionsHavePriorityEvenIfTheLocalCallbackReturnsTrue() = runBlocking {
        val gate = AdmissionController(FileAdmissionStore(file), BuiltInCatalogExecutionSource, userHttpsApproved = { true })
        val catalog = target("https://cp.cloudflare.com/")
        assertEquals(notAllowed, gate.authorizeExecution(catalog, ProbeMode.BACKGROUND))
        assertEquals(notAllowed, gate.scoped(catalog, ProbeMode.BACKGROUND).authorize(attempt(catalog)))
        val alias = testAttempt("dns.google", targetKey = "HTTPS:GET:https://dns.google:8443/custom")
        assertEquals(notAllowed, gate.scoped(original, ProbeMode.BACKGROUND).authorize(alias))
    }

    @Test
    fun copyRestartAndRegrantShareTheExactSameCooldownAndDailyBudget() = runBlocking {
        val sameEndpoint = target("HTTPS://OWNER.EXAMPLE.TEST:443/health")
        assertEquals(original, sameEndpoint)
        val store = FileAdmissionStore(file)
        val firstGate = gate(store)
        val first = firstGate.scoped(original, ProbeMode.BACKGROUND)
        val primary = attempt(original)
        assertEquals(AdmissionDecision.Allowed, first.authorize(primary))
        assertEquals(AdmissionDecision.Allowed, first.authorize(bootstrap(original.identity.endpointKey)))
        assertEquals(AdmissionDecision.Allowed, first.authorize(primary.copy(role = ProbeAttemptRole.TRANSPORT)))
        approvedKeys.clear()
        assertEquals(notAllowed, firstGate.authorizeExecution(sameEndpoint, ProbeMode.BACKGROUND))
        approvedKeys += original.targetKey
        val restarted = gate(FileAdmissionStore(file))
        clock.current = start.plusSeconds(299)
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, start.plusSeconds(300)),
            restarted.authorizeExecution(sameEndpoint, ProbeMode.BACKGROUND),
        )

        val retryAfter = start.plusSeconds(86_400)
        first.reportRestriction(primary, RestrictionReason.RATE_LIMITED, retryAfter)
        clock.current = start.plusSeconds(300)
        val withRetryAfter = gate(FileAdmissionStore(file))
        assertEquals(
            AdmissionDecision.Denied(SkipReason.COOLDOWN, retryAfter),
            withRetryAfter.authorizeExecution(sameEndpoint, ProbeMode.BACKGROUND),
        )
        approvedKeys.clear()
        approvedKeys += original.targetKey
        clock.current = retryAfter
        assertEquals(AdmissionDecision.Allowed, gate(FileAdmissionStore(file)).authorizeExecution(sameEndpoint, ProbeMode.BACKGROUND))
    }

    @Test
    fun dailyEndpointBudgetIncludesDnsAndSurvivesReapprovalAndRestart() = runBlocking {
        val policy = AdmissionPolicy(endpointDailyLimit = 3)
        val first = gate(FileAdmissionStore(file), policy).scoped(original, ProbeMode.BACKGROUND)
        assertEquals(AdmissionDecision.Allowed, first.authorize(attempt(original)))
        assertEquals(AdmissionDecision.Allowed, first.authorize(bootstrap(original.identity.endpointKey)))
        assertEquals(AdmissionDecision.Allowed, first.authorize(attempt(original, ProbeAttemptRole.TRANSPORT)))
        approvedKeys.clear()
        approvedKeys += original.targetKey
        val reopened = gate(FileAdmissionStore(file), policy)
        clock.current = start.plusSeconds(300)
        assertEquals(
            AdmissionDecision.Denied(SkipReason.BUDGET, start.plusSeconds(86_400)),
            reopened.authorizeExecution(original, ProbeMode.BACKGROUND),
        )
        clock.current = start.plusSeconds(86_400)
        assertEquals(AdmissionDecision.Allowed, reopened.authorizeExecution(original, ProbeMode.BACKGROUND))
    }

    private fun gate(store: AdmissionStore, policy: AdmissionPolicy = AdmissionPolicy()) =
        AdmissionController(store, BuiltInCatalogExecutionSource, policy, clock, userHttpsApproved = {
            it.targetKey in approvedKeys
        })

    private fun target(url: String): ProbeExecutionTarget {
        val config = ProbeConfig(
            ProbeId("owner-test"), "Owned target",
            ProbeRequest.Http(URI(url), HttpMethod.GET, HttpExpectation(200..299)), 5.seconds,
        )
        val endpoint = CatalogProbeEndpointResolver().resolve(config)
        return ProbeExecutionTarget(endpoint.identity, ProbeProtocol.HTTPS, endpoint.targetKey)
    }

    private fun attempt(target: ProbeExecutionTarget, role: ProbeAttemptRole = ProbeAttemptRole.PRIMARY) =
        ProbeAttempt(target.targetKey, target.protocol, role, target.identity.endpointKey, target.identity.infrastructureKey)

    private fun bootstrap(host: String) = ProbeAttempt(
        ProbeTargetKey.dnsBootstrap(host), ProbeProtocol.DNS_SYSTEM, ProbeAttemptRole.DNS_BOOTSTRAP, host, "system-dns",
    )

    private val notAllowed = AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
}
