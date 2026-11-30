package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.catalog.BuiltInCatalog
import io.github.chuck852.linksonda.catalog.BuiltInCatalogExecutionSource
import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeEndpointResolver
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeProtocol
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.domain.normalizeHost
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class AdmissionAssessment(
    val decision: AdmissionDecision,
    val effectiveInterval: Duration? = null,
    val approval: ProbeEndpointApproval? = null,
    val operationQualified: Boolean = false,
)

/**
 * The single app-scoped admission gate. It is keyed only by admission group, endpoint and the
 * global bucket: network, profile or catalog-source changes share one budget and one cooldown set.
 */
class AdmissionController(
    private val store: AdmissionStore,
    private val policyIndex: ProbeEndpointPolicyIndex,
    private val policy: AdmissionPolicy = AdmissionPolicy(),
    private val clock: Clock = Clock.systemUTC(),
    private val random: Random = Random.Default,
    private val effectiveLimits: (ProbeEndpointIdentity) -> EffectiveAdmissionLimits = policy::limitsFor,
    private val userHttpsApproved: (ProbeExecutionTarget) -> Boolean = { false },
) : ProbeAdmissionGate {
    private val inMemoryCooldowns = ConcurrentHashMap<String, Instant>()
    private val logger = Logger.getLogger(AdmissionController::class.java.name)

    override suspend fun authorizeExecution(
        target: ProbeExecutionTarget,
        mode: ProbeMode,
    ): AdmissionDecision = authorizeInSeries(target, mode, series = null)

    internal suspend fun authorizeInSeries(
        target: ProbeExecutionTarget,
        mode: ProbeMode,
        series: AdmissionSeries?,
    ): AdmissionDecision = inspect(target, mode, series, checkGroup = series != null)

    /** The editor uses the same concrete operation, approval and active ledger as execution. */
    internal suspend fun assess(
        config: ProbeConfig,
        mode: ProbeMode,
        resolver: ProbeEndpointResolver,
    ): AdmissionAssessment {
        val endpoint = try {
            resolver.resolve(config)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return AdmissionAssessment(AdmissionDecision.Denied(SkipReason.NOT_ALLOWED))
        }
        val protocol = config.request.protocol()
        val identity = endpoint.identity
        val qualifies = protocol in identity.allowedProtocols && endpoint.targetKey in identity.allowedTargets
        val decision = if (qualifies) {
            inspect(ProbeExecutionTarget(identity, protocol, endpoint.targetKey), mode, series = null, checkGroup = true)
        } else {
            AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        }
        val interval = effectiveLimits(identity).groupMinimumInterval.takeUnless {
            identity.admissionGroup == SYSTEM_DNS
        }
        return AdmissionAssessment(decision, interval, identity.approval, qualifies)
    }

    private suspend fun inspect(
        target: ProbeExecutionTarget,
        mode: ProbeMode,
        series: AdmissionSeries?,
        checkGroup: Boolean,
    ): AdmissionDecision {
        val localApproval = mode == ProbeMode.BACKGROUND && isLocallyApproved(target)
        approvalDenial(target.identity, target.protocol, target.targetKey, mode, localApproval)?.let { return it }
        return try {
            val now = clock.instant()
            val snapshot = store.snapshot()
            if (snapshot.corrupted) {
                AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
            } else {
                cooldownDenial(target.identity, snapshot, now)
                    ?: (if (checkGroup || localApproval) {
                        quotaDenial(target.identity, snapshot, now, null, series, target.protocol, target.targetKey)
                    } else {
                        globalDenial(snapshot, effectiveLimits(target.identity), now)
                    })
                    ?: seriesDenial(snapshot, series, mode, payloadBound(target.protocol))
            } ?: AdmissionDecision.Allowed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Level.WARNING, "Admission store unavailable; denying probe", e)
            AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        }
    }

    override fun scoped(target: ProbeExecutionTarget, mode: ProbeMode): ProbeAdmission =
        scopedInSeries(target, mode, series = null)

    internal fun scopedInSeries(
        target: ProbeExecutionTarget,
        mode: ProbeMode,
        series: AdmissionSeries?,
        stepBudget: AdmissionStepBudget? = null,
    ): ProbeAdmission = ScopedAdmission(this, target, mode, series, stepBudget)

    private suspend fun authorizeAttempt(
        initial: ProbeExecutionTarget,
        mode: ProbeMode,
        attempt: ProbeAttempt,
        primaryAdmitted: Boolean,
        scopeId: String,
        series: AdmissionSeries?,
        stepBudget: AdmissionStepBudget?,
        charge: Boolean,
    ): AdmissionDecision {
        if (attempt.role == ProbeAttemptRole.REDIRECT &&
            (mode == ProbeMode.BACKGROUND || stepBudget != null ||
                initial.identity.admissionGroup == BuiltInCatalog.GITHUB_REST_META_GROUP)
        ) {
            return AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        }
        val identity = resolveIdentity(attempt)
            ?: return AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        val context = currentCoroutineContext()
        return try {
            store.update { snapshot ->
                context.ensureActive()
                if (snapshot.corrupted) {
                    AdmissionUpdate(snapshot, AdmissionDecision.Denied(SkipReason.NOT_ALLOWED))
                } else {
                    val now = clock.instant()
                    // Check the live grant inside the ledger transaction, after any wait for it.
                    val localApproval = mode == ProbeMode.BACKGROUND &&
                        (attempt.role == ProbeAttemptRole.PRIMARY || primaryAdmitted) &&
                        canUseLocalApproval(initial, attempt, identity) && isLocallyApproved(initial)
                    val payloadBytes = payloadBound(attempt.protocol)
                    val denied = approvalDenial(identity, attempt.protocol, attempt.targetKey, mode, localApproval)
                        ?: cooldownDenial(identity, snapshot, now)
                        ?: quotaDenial(identity, snapshot, now, scopeId, series, attempt.protocol, attempt.targetKey)
                        ?: seriesDenial(snapshot, series, mode, payloadBytes)
                        ?: stepDenial(snapshot, scopeId, stepBudget, payloadBytes)
                        ?: ownedResourceDenial(snapshot, series, scopeId, localApproval, payloadBytes)
                    if (denied != null) {
                        AdmissionUpdate(snapshot, denied)
                    } else if (!charge) {
                        AdmissionUpdate(snapshot, AdmissionDecision.Allowed)
                    } else {
                        // Never commit a grant for a run that was already cancelled.
                        context.ensureActive()
                        val granted = snapshot
                            .pruned(policy, now)
                            .withGrant(scopesFor(identity), now, scopeId, series?.id, payloadBytes)
                        AdmissionUpdate(granted, AdmissionDecision.Allowed)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Level.WARNING, "Admission store unavailable; denying probe", e)
            AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        }
    }

    private suspend fun recordObservedBytes(scopeId: String, sentBytes: Long?, receivedBytes: Long?) {
        if (sentBytes == null && receivedBytes == null) return
        require(sentBytes == null || sentBytes >= 0)
        require(receivedBytes == null || receivedBytes >= 0)
        try {
            store.update { snapshot ->
                if (scopeId in snapshot.transfers || snapshot.reservations.none { it.scopeId == scopeId }) {
                    AdmissionUpdate(snapshot, Unit)
                } else {
                    val transfer = AdmissionTransfer(clock.instant(), sentBytes, receivedBytes)
                    AdmissionUpdate(snapshot.copy(transfers = snapshot.transfers + (scopeId to transfer)), Unit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Level.WARNING, "Failed to persist observed admission bytes", e)
        }
    }

    internal suspend fun reportRestriction(
        attempt: ProbeAttempt,
        reason: RestrictionReason,
        retryAt: Instant?,
    ) {
        val identity = resolveIdentity(attempt) ?: return
        val now = clock.instant()
        val until = effectiveCooldown(reason, retryAt, now)
        rememberCooldown(identity, until)
        try {
            // The restriction has already been observed. A concurrent cancellation must not
            // discard the server's deadline while waiting for the local ledger transaction.
            withContext(NonCancellable) {
                store.update { snapshot ->
                    AdmissionUpdate(
                        snapshot.pruned(policy, now).withCooldown(identity, until),
                        Unit,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(
                Level.WARNING,
                "Failed to persist admission cooldown; keeping it in memory",
                e,
            )
        }
    }

    private fun resolveIdentity(attempt: ProbeAttempt): ProbeEndpointIdentity? {
        if (attempt.infrastructureKey == SYSTEM_DNS) {
            return systemDnsIdentity(attempt)
        }
        val resolved = try {
            policyIndex.resolve(attempt)
        } catch (e: Exception) {
            logger.log(Level.WARNING, "Endpoint policy lookup failed; denying probe", e)
            return null
        }
        return resolved ?: userIdentity(attempt)
    }

    private fun systemDnsIdentity(attempt: ProbeAttempt): ProbeEndpointIdentity? {
        val host = normalizeHost(attempt.endpointKey) ?: return null
        return ProbeEndpointIdentity(
            endpointKey = host,
            infrastructureKey = SYSTEM_DNS,
            admissionGroup = SYSTEM_DNS,
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            allowedProtocols = setOf(ProbeProtocol.DNS_SYSTEM),
            allowedTargets = setOf(attempt.targetKey),
        )
    }

    private fun userIdentity(attempt: ProbeAttempt): ProbeEndpointIdentity? {
        val host = when (attempt.protocol) {
            ProbeProtocol.DNS_UDP,
            ProbeProtocol.DNS_TCP,
            ProbeProtocol.DOH,
            ProbeProtocol.DOT,
            -> normalizeHost(attempt.infrastructureKey) ?: normalizeHost(attempt.endpointKey)

            else -> normalizeHost(attempt.endpointKey)
        } ?: return null
        return ProbeEndpointIdentity(
            endpointKey = host,
            infrastructureKey = normalizeHost(attempt.infrastructureKey) ?: host,
            admissionGroup = "user:$host",
            approval = ProbeEndpointApproval.MANUAL_ONLY,
            allowedProtocols = setOf(attempt.protocol),
            allowedTargets = setOf(attempt.targetKey),
        )
    }

    private fun approvalDenial(
        identity: ProbeEndpointIdentity,
        protocol: ProbeProtocol,
        targetKey: String,
        mode: ProbeMode,
        localApproval: Boolean,
    ): AdmissionDecision.Denied? {
        if (protocol !in identity.allowedProtocols || targetKey !in identity.allowedTargets) {
            return AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        }
        val allowed = when (identity.approval) {
            ProbeEndpointApproval.BACKGROUND_APPROVED -> true
            ProbeEndpointApproval.MANUAL_ONLY -> mode == ProbeMode.MANUAL || localApproval
            ProbeEndpointApproval.UNVERIFIED,
            ProbeEndpointApproval.DISABLED,
            -> false
        }
        return if (allowed) null else AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
    }

    private fun isLocallyApproved(target: ProbeExecutionTarget): Boolean {
        val host = target.identity.endpointKey
        return target.protocol == ProbeProtocol.HTTPS && target.identity.isUserHost(host) && userHttpsApproved(target)
    }

    private fun canUseLocalApproval(
        initial: ProbeExecutionTarget,
        attempt: ProbeAttempt,
        identity: ProbeEndpointIdentity,
    ): Boolean {
        val host = initial.identity.endpointKey
        if (normalizeHost(attempt.endpointKey) != host) return false
        return when (attempt.role) {
            ProbeAttemptRole.PRIMARY, ProbeAttemptRole.TRANSPORT ->
                attempt.protocol == ProbeProtocol.HTTPS && attempt.targetKey == initial.targetKey &&
                    normalizeHost(attempt.infrastructureKey) == host && identity.isUserHost(host)

            ProbeAttemptRole.DNS_BOOTSTRAP ->
                attempt.protocol == ProbeProtocol.DNS_SYSTEM && attempt.targetKey == ProbeTargetKey.dnsBootstrap(host) &&
                    identity.admissionGroup == SYSTEM_DNS && attempt.infrastructureKey == SYSTEM_DNS

            else -> false
        }
    }

    private fun ProbeEndpointIdentity.isUserHost(host: String): Boolean =
        approval == ProbeEndpointApproval.MANUAL_ONLY && endpointKey == host &&
            infrastructureKey == host && admissionGroup == "user:$host"

    private fun scopesFor(identity: ProbeEndpointIdentity): List<String> = listOf(
        groupAdmissionScope(identity.admissionGroup),
        endpointAdmissionScope(identity.endpointKey),
        GLOBAL_ADMISSION_SCOPE,
    )

    private fun cooldownDenial(
        identity: ProbeEndpointIdentity,
        snapshot: AdmissionSnapshot,
        now: Instant,
    ): AdmissionDecision.Denied? {
        val until = cooldownUntil(identity, snapshot, now) ?: return null
        return AdmissionDecision.Denied(SkipReason.COOLDOWN, until)
    }

    private fun cooldownUntil(
        identity: ProbeEndpointIdentity,
        snapshot: AdmissionSnapshot,
        now: Instant,
    ): Instant? {
        val keys = listOf(
            groupAdmissionScope(identity.admissionGroup),
            endpointAdmissionScope(identity.endpointKey),
        )
        val persisted = keys.mapNotNull(snapshot.cooldowns::get)
        val memory = keys.mapNotNull(inMemoryCooldowns::get)
        return (persisted + memory).filter { it > now }.maxOrNull()
    }

    private fun quotaDenial(
        identity: ProbeEndpointIdentity,
        snapshot: AdmissionSnapshot,
        now: Instant,
        scopeId: String?,
        series: AdmissionSeries?,
        protocol: ProbeProtocol,
        targetKey: String,
    ): AdmissionDecision.Denied? {
        val limits = effectiveLimits(identity)
        val group = groupAdmissionScope(identity.admissionGroup)
        val endpoint = endpointAdmissionScope(identity.endpointKey)
        val windowStart = now - policy.window
        // system-dns is a shared resolver service, not a probed resource group. Its attempts are
        // still counted against the group/global budgets, but the 300 s resource interval must not
        // throttle the bootstrap of every subsequent hostname probe.
        if (identity.admissionGroup != SYSTEM_DNS) {
            snapshot.grantTimes(group, windowStart).maxOrNull()?.let { last ->
                val next = last + limits.groupMinimumInterval
                if (now < next) {
                    val latest = snapshot.reservations.lastOrNull { it.committedAt == last && group in it.scopes }
                    val sameScope = scopeId != null && latest?.scopeId == scopeId
                    val comparableSeries = series != null && latest?.seriesId == series.id &&
                        BuiltInCatalogExecutionSource.isPublicDnsOperation(identity, protocol, targetKey)
                    if (!sameScope && !comparableSeries) return AdmissionDecision.Denied(SkipReason.COOLDOWN, next)
                }
            }
        }
        if (snapshot.count(group, windowStart) >= limits.groupDailyLimit) {
            return AdmissionDecision.Denied(
                SkipReason.BUDGET,
                nextSlot(snapshot, group, windowStart),
            )
        }
        if (snapshot.count(endpoint, windowStart) >= limits.endpointDailyLimit) {
            return AdmissionDecision.Denied(
                SkipReason.BUDGET,
                nextSlot(snapshot, endpoint, windowStart),
            )
        }
        return globalDenial(snapshot, limits, now)
    }

    private fun seriesDenial(
        snapshot: AdmissionSnapshot,
        series: AdmissionSeries?,
        mode: ProbeMode,
        payloadBytes: Int,
    ): AdmissionDecision.Denied? {
        if (series == null) return null
        if (!series.permits(mode)) return AdmissionDecision.Denied(SkipReason.NOT_ALLOWED)
        val grants = snapshot.reservations.filter { it.committedAt != null && it.seriesId == series.id }
        if (series.expired() || grants.size >= series.kind.maxAttempts ||
            grants.sumOf(AdmissionReservation::reservedPayloadBytes) + payloadBytes > series.kind.maxPayloadBytes
        ) {
            return AdmissionDecision.Denied(SkipReason.BUDGET)
        }
        return null
    }

    private fun ownedResourceDenial(
        snapshot: AdmissionSnapshot,
        series: AdmissionSeries?,
        scopeId: String,
        localApproval: Boolean,
        payloadBytes: Int,
    ): AdmissionDecision.Denied? {
        // A periodic profile may contain multiple independently approved owned resources.
        // One local HTTPS approval cannot spend the entire periodic budget on alternate routes.
        if (series?.kind != AdmissionSeriesKind.PERIODIC || !localApproval) return null
        val grants = snapshot.reservations.filter { it.committedAt != null && it.scopeId == scopeId }
        val budget = AdmissionSeriesKind.OWN_RESOURCE
        return if (grants.size >= budget.maxAttempts ||
            grants.sumOf(AdmissionReservation::reservedPayloadBytes) + payloadBytes > budget.maxPayloadBytes
        ) {
            AdmissionDecision.Denied(SkipReason.BUDGET)
        } else {
            null
        }
    }

    private fun stepDenial(
        snapshot: AdmissionSnapshot,
        scopeId: String,
        budget: AdmissionStepBudget?,
        payloadBytes: Int,
    ): AdmissionDecision.Denied? {
        if (budget == null) return null
        val grants = snapshot.reservations.filter { it.committedAt != null && it.scopeId == scopeId }
        return if (grants.size >= budget.maxAttempts ||
            grants.sumOf { it.reservedPayloadBytes.toLong() } + payloadBytes > budget.maxPayloadBytes
        ) {
            AdmissionDecision.Denied(SkipReason.BUDGET)
        } else {
            null
        }
    }

    private fun payloadBound(protocol: ProbeProtocol): Int = when (protocol) {
        ProbeProtocol.DNS_UDP, ProbeProtocol.DNS_TCP, ProbeProtocol.DOH, ProbeProtocol.DOT -> MAX_DNS_PAYLOAD_BYTES
        ProbeProtocol.HTTP, ProbeProtocol.HTTPS -> 64 * 1024
        else -> 0
    }

    private fun globalDenial(
        snapshot: AdmissionSnapshot,
        limits: EffectiveAdmissionLimits,
        now: Instant,
    ): AdmissionDecision.Denied? {
        // Every authorized hop consumes the global bucket. This is the hard per-install ceiling
        // from PROBE_POLICY: a run that needs more outbound attempts is skipped with BUDGET rather
        // than allowed to exceed the ceiling, even mid-run.
        val minuteStart = now - 60.seconds
        if (snapshot.count(GLOBAL_ADMISSION_SCOPE, minuteStart) >= limits.globalPerMinute) {
            return AdmissionDecision.Denied(
                SkipReason.BUDGET,
                snapshot.grantTimes(GLOBAL_ADMISSION_SCOPE, minuteStart).minOrNull()
                    ?.plus(60.seconds),
            )
        }
        val windowStart = now - policy.window
        if (snapshot.count(GLOBAL_ADMISSION_SCOPE, windowStart) >= limits.globalDailyLimit) {
            return AdmissionDecision.Denied(
                SkipReason.BUDGET,
                nextSlot(snapshot, GLOBAL_ADMISSION_SCOPE, windowStart),
            )
        }
        return null
    }

    private fun nextSlot(snapshot: AdmissionSnapshot, scope: String, since: Instant): Instant? =
        snapshot.grantTimes(scope, since).minOrNull()?.plus(policy.window)

    private fun rememberCooldown(identity: ProbeEndpointIdentity, until: Instant) {
        val keys = listOf(
            groupAdmissionScope(identity.admissionGroup),
            endpointAdmissionScope(identity.endpointKey),
        )
        keys.forEach { key ->
            inMemoryCooldowns.merge(key, until) { current, candidate -> maxOf(current, candidate) }
        }
    }

    private fun effectiveCooldown(
        reason: RestrictionReason,
        retryAt: Instant?,
        now: Instant,
    ): Instant {
        val base = when (reason) {
            RestrictionReason.RATE_LIMITED -> RATE_LIMITED_BACKOFF
            RestrictionReason.ACCESS_DENIED -> ACCESS_DENIED_BACKOFF
            RestrictionReason.CHALLENGE -> CHALLENGE_BACKOFF
        }
        val jitterCeiling = maxOf(1L, base.inWholeSeconds / 10 + 1)
        val backoff = now + base + random.nextLong(jitterCeiling).seconds
        val floor = now + MINIMUM_RESTRICTION_COOLDOWN
        // A server header may extend a policy backoff, never shorten it below the reason minimum.
        return listOfNotNull(retryAt, floor, backoff).max()
    }

    private class ScopedAdmission(
        private val controller: AdmissionController,
        private val initial: ProbeExecutionTarget,
        private val mode: ProbeMode,
        private val series: AdmissionSeries?,
        private val stepBudget: AdmissionStepBudget?,
    ) : ProbeAdmission, AdmissionAccounting {
        private val scopeId = UUID.randomUUID().toString()
        @Volatile private var primaryAdmitted = false

        override suspend fun authorize(attempt: ProbeAttempt): AdmissionDecision = decide(attempt, charge = true)

        override suspend fun checkOperation(attempt: ProbeAttempt): AdmissionDecision = decide(attempt, charge = false)

        private suspend fun decide(attempt: ProbeAttempt, charge: Boolean): AdmissionDecision {
            val decision = controller.authorizeAttempt(
                initial, mode, attempt, primaryAdmitted, scopeId, series, stepBudget, charge,
            )
            if (decision == AdmissionDecision.Allowed && attempt.role == ProbeAttemptRole.PRIMARY &&
                attempt.targetKey == initial.targetKey && attempt.protocol == initial.protocol
            ) {
                primaryAdmitted = true
            }
            return decision
        }

        override suspend fun recordObservedBytes(sentBytes: Long?, receivedBytes: Long?) =
            controller.recordObservedBytes(scopeId, sentBytes, receivedBytes)

        override suspend fun reportRestriction(
            attempt: ProbeAttempt,
            reason: RestrictionReason,
            retryAt: Instant?,
        ) = controller.reportRestriction(attempt, reason, retryAt)
    }

    private companion object {
        const val SYSTEM_DNS = "system-dns"
        val MINIMUM_RESTRICTION_COOLDOWN: Duration = 60.seconds
        val RATE_LIMITED_BACKOFF: Duration = 15.minutes
        val ACCESS_DENIED_BACKOFF: Duration = 1.hours
        val CHALLENGE_BACKOFF: Duration = 6.hours
    }
}

private fun AdmissionSnapshot.withGrant(
    scopes: List<String>,
    now: Instant,
    scopeId: String,
    seriesId: String?,
    reservedPayloadBytes: Int,
): AdmissionSnapshot {
    // Charge the attempt and commit its reservation in the same snapshot, so one atomic write
    // cannot leave a reusable preliminary grant or an attempt without its audit record.
    val updatedAttempts = attempts.toMutableMap()
    scopes.forEach { scope ->
        updatedAttempts[scope] = updatedAttempts[scope].orEmpty() + now
    }
    return copy(
        attempts = updatedAttempts,
        reservations = reservations + AdmissionReservation(
            id = UUID.randomUUID().toString(),
            scopes = scopes.toSet(),
            createdAt = now,
            committedAt = now,
            scopeId = scopeId,
            seriesId = seriesId,
            reservedPayloadBytes = reservedPayloadBytes,
        ),
    )
}

internal fun AdmissionSnapshot.pruned(policy: AdmissionPolicy, now: Instant): AdmissionSnapshot {
    if (corrupted) return this
    val cutoff = now - policy.window
    val reservationCutoff = now - policy.reservationTtl
    return copy(
        attempts = attempts
            .mapValues { (_, times) -> times.filter { it > cutoff } }
            .filterValues { it.isNotEmpty() },
        reservations = reservations.filter { reservation ->
            if (reservation.committedAt == null) {
                reservation.createdAt > reservationCutoff
            } else {
                reservation.createdAt > cutoff
            }
        },
        cooldowns = cooldowns.filterValues { it > now },
        transfers = transfers.filterValues { it.recordedAt > cutoff },
    )
}

private fun AdmissionSnapshot.withCooldown(
    identity: ProbeEndpointIdentity,
    until: Instant,
): AdmissionSnapshot {
    val keys = listOf(
        groupAdmissionScope(identity.admissionGroup),
        endpointAdmissionScope(identity.endpointKey),
    )
    val updated = cooldowns.toMutableMap()
    keys.forEach { key ->
        updated[key] = maxOf(updated[key] ?: until, until)
    }
    return copy(cooldowns = updated)
}

private operator fun Instant.plus(duration: Duration): Instant = plusSeconds(duration.inWholeSeconds)

private operator fun Instant.minus(duration: Duration): Instant = minusSeconds(duration.inWholeSeconds)
