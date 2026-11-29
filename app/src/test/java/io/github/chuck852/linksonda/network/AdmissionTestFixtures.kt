package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeAttemptRole
import io.github.chuck852.linksonda.domain.ProbeEndpointApproval
import io.github.chuck852.linksonda.domain.ProbeEndpointIdentity
import io.github.chuck852.linksonda.domain.ProbeEndpointLimits
import io.github.chuck852.linksonda.domain.ProbeEndpointPolicyIndex
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeProtocol
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration

internal class MutableClock(var current: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = current
}

internal fun httpsTargetKey(host: String, port: Int = 443, path: String = "/"): String =
    "HTTPS:GET:https://$host:$port$path"

internal fun testIdentity(
    host: String,
    group: String = host,
    approval: ProbeEndpointApproval = ProbeEndpointApproval.MANUAL_ONLY,
    protocols: Set<ProbeProtocol> = setOf(ProbeProtocol.HTTPS),
    targets: Set<String> = setOf(httpsTargetKey(host)),
    limits: ProbeEndpointLimits = ProbeEndpointLimits(),
): ProbeEndpointIdentity = ProbeEndpointIdentity(
    endpointKey = host,
    infrastructureKey = host,
    admissionGroup = group,
    approval = approval,
    allowedProtocols = protocols,
    allowedTargets = targets,
    limits = limits,
)

internal fun testAttempt(
    host: String,
    protocol: ProbeProtocol = ProbeProtocol.HTTPS,
    targetKey: String = httpsTargetKey(host),
    role: ProbeAttemptRole = ProbeAttemptRole.PRIMARY,
    infrastructureKey: String = host,
): ProbeAttempt = ProbeAttempt(
    targetKey = targetKey,
    protocol = protocol,
    role = role,
    endpointKey = host,
    infrastructureKey = infrastructureKey,
)

internal fun testTarget(
    identity: ProbeEndpointIdentity,
    protocol: ProbeProtocol = ProbeProtocol.HTTPS,
    targetKey: String = httpsTargetKey(identity.endpointKey),
): ProbeExecutionTarget = ProbeExecutionTarget(identity, protocol, targetKey)

internal class MapPolicyIndex(
    private val identities: Map<String, ProbeEndpointIdentity>,
) : ProbeEndpointPolicyIndex {
    override fun resolve(attempt: ProbeAttempt): ProbeEndpointIdentity? =
        identities[attempt.endpointKey] ?: identities[attempt.infrastructureKey]
}

internal fun permissivePolicy(
    groupMinimumInterval: Duration = Duration.ZERO,
    groupDailyLimit: Int = 288,
    endpointDailyLimit: Int = 288,
    globalPerMinute: Int = 6,
    globalDailyLimit: Int = 1_000,
) = AdmissionPolicy(
    groupMinimumInterval = groupMinimumInterval,
    groupDailyLimit = groupDailyLimit,
    endpointDailyLimit = endpointDailyLimit,
    globalPerMinute = globalPerMinute,
    globalDailyLimit = globalDailyLimit,
)
