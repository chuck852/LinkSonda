package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity

@Suppress("UNUSED_PARAMETER")
internal fun monitoringFixtureIdentity(attempt: ProbeAttempt): ProbeEndpointIdentity? = null

@Suppress("UNUSED_PARAMETER")
internal fun monitoringFixtureLimits(
    identity: ProbeEndpointIdentity,
    limits: EffectiveAdmissionLimits,
): EffectiveAdmissionLimits = limits
