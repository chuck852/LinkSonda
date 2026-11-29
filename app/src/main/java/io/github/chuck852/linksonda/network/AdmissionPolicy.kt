package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Application-wide admission ceilings from PROBE_POLICY. Catalog limits may only make a single
 * endpoint/group stricter; they never raise the global budget.
 */
data class AdmissionPolicy(
    val groupMinimumInterval: Duration = 300.seconds,
    val groupDailyLimit: Int = 288,
    val endpointDailyLimit: Int = 288,
    val globalPerMinute: Int = 6,
    val globalDailyLimit: Int = 1_000,
    val window: Duration = 24.hours,
    val reservationTtl: Duration = 30.seconds,
) {
    init {
        require(groupMinimumInterval >= Duration.ZERO)
        require(groupDailyLimit >= 0)
        require(endpointDailyLimit >= 0)
        require(globalPerMinute >= 0)
        require(globalDailyLimit >= 0)
        require(window > Duration.ZERO)
        require(reservationTtl > Duration.ZERO)
    }

    fun limitsFor(identity: ProbeEndpointIdentity): EffectiveAdmissionLimits {
        val catalog = identity.limits
        return EffectiveAdmissionLimits(
            // A longer catalog interval is stricter; a shorter one cannot reopen the default.
            groupMinimumInterval = maxOf(groupMinimumInterval, catalog.minimumInterval ?: Duration.ZERO),
            groupDailyLimit = minOf(groupDailyLimit, catalog.groupDailyLimit ?: groupDailyLimit),
            endpointDailyLimit = minOf(endpointDailyLimit, catalog.endpointDailyLimit ?: endpointDailyLimit),
            globalPerMinute = globalPerMinute,
            globalDailyLimit = globalDailyLimit,
        )
    }
}

data class EffectiveAdmissionLimits(
    val groupMinimumInterval: Duration,
    val groupDailyLimit: Int,
    val endpointDailyLimit: Int,
    val globalPerMinute: Int,
    val globalDailyLimit: Int,
)
