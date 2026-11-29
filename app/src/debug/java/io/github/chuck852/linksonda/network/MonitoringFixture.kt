package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.BuildConfig
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeProtocol
import kotlin.time.Duration.Companion.seconds

private const val FIXTURE_GROUP = "local-monitoring-fixture"
private const val LOOPBACK = "127.0.0.1"
private val fixtureTargets = setOf(
    "HTTPS:GET:https://127.0.0.1:18473/health",
    "HTTPS:GET:https://127.0.0.1:18473/slow",
)

internal fun monitoringFixtureIdentity(attempt: ProbeAttempt): ProbeEndpointIdentity? =
    localMonitoringFixtureIdentity(attempt, BuildConfig.MONITORING_FIXTURE)

internal fun localMonitoringFixtureIdentity(attempt: ProbeAttempt, enabled: Boolean): ProbeEndpointIdentity? {
    if (!enabled || attempt.endpointKey != LOOPBACK || attempt.infrastructureKey != LOOPBACK ||
        attempt.protocol != ProbeProtocol.HTTPS || attempt.targetKey !in fixtureTargets ||
        attempt.role !in setOf(ProbeAttemptRole.PRIMARY, ProbeAttemptRole.TRANSPORT)
    ) return null
    return ProbeEndpointIdentity(
        endpointKey = LOOPBACK,
        infrastructureKey = LOOPBACK,
        admissionGroup = FIXTURE_GROUP,
        approval = ProbeEndpointApproval.BACKGROUND_APPROVED,
        allowedProtocols = setOf(ProbeProtocol.HTTPS),
        allowedTargets = fixtureTargets,
    )
}

internal fun monitoringFixtureLimits(
    identity: ProbeEndpointIdentity,
    limits: EffectiveAdmissionLimits,
): EffectiveAdmissionLimits =
    if (BuildConfig.MONITORING_FIXTURE && identity.admissionGroup == FIXTURE_GROUP) {
        limits.copy(
            groupMinimumInterval = 10.seconds,
            groupDailyLimit = minOf(limits.groupDailyLimit, 48),
            endpointDailyLimit = minOf(limits.endpointDailyLimit, 48),
        )
    } else {
        limits
    }
