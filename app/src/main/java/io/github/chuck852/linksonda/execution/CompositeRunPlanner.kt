package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.CompositeComponent
import io.github.chuck852.linksonda.domain.CompositeCost
import io.github.chuck852.linksonda.domain.CompositeOmission
import io.github.chuck852.linksonda.domain.CompositePlan
import io.github.chuck852.linksonda.domain.CompositeRunMode
import io.github.chuck852.linksonda.domain.CompositeServiceDependency
import io.github.chuck852.linksonda.domain.CompositeUnmeasured
import io.github.chuck852.linksonda.domain.DnsQuestion
import io.github.chuck852.linksonda.domain.DnsTransport
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.normalizeHost
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
import io.github.chuck852.linksonda.network.MAX_DNS_PAYLOAD_BYTES

fun planCompositeRun(
    profile: MonitoringProfile,
    mode: CompositeRunMode,
    services: List<CompositeServiceDependency> = emptyList(),
    missingGroups: List<String> = emptyList(),
): CompositePlan = prepareCompositeRun(profile, mode, services, missingGroups).plan

internal data class PlannedComponent(
    val config: ProbeConfig,
    val cost: CompositeCost,
    val fallbackPayloadBytes: Long?,
)

internal data class DnsRefinement(
    val trigger: ProbeKey,
    val step: PlannedComponent,
)

internal data class PreparedCompositeRun(
    val plan: CompositePlan,
    val steps: List<PlannedComponent>,
    val refinement: DnsRefinement?,
    val unmeasured: List<CompositeUnmeasured>,
)

internal fun prepareCompositeRun(
    profile: MonitoringProfile,
    mode: CompositeRunMode,
    services: List<CompositeServiceDependency>,
    missingGroups: List<String>,
): PreparedCompositeRun {
    val budget = AdmissionSeriesKind.MANUAL_RUN
    var total = CompositeCost(0, 0, 0)
    val omitted = linkedMapOf<ProbeKey, CompositeOmission>()
    val enabled = profile.preset.probes.filter { config ->
        if (config.id in profile.disabledProbeIds) omitted[config.key] = CompositeOmission.DISABLED
        config.id !in profile.disabledProbeIds
    }
    val selected = enabled.mapNotNull { config ->
        if (mode == CompositeRunMode.BASIC && config.id in profile.extendedProbeIds) {
            omitted[config.key] = CompositeOmission.EXTENDED_ONLY
            return@mapNotNull null
        }
        val planned = config.estimateComponent()
        if (!total.fits(planned.cost, budget)) {
            omitted[config.key] = CompositeOmission.PLAN_LIMIT
            return@mapNotNull null
        }
        total += planned.cost
        planned
    }
    // Reserve the optional alternative after the requested plan. It measures the same
    // question independently and cannot supply bootstrap addresses for the original chain.
    val refinement = if (mode == CompositeRunMode.BASIC) {
        selected.firstNotNullOfOrNull { primary ->
            val request = primary.config.request as? ProbeRequest.SystemDns ?: return@firstNotNullOfOrNull null
            enabled.asSequence()
                .filter { it.id in profile.extendedProbeIds }
                .filter { it.request.alternativeQuestion()?.sameQuestion(request.question) == true }
                .map { it.estimateComponent() }
                .firstOrNull { total.fits(it.cost, budget) }
                ?.let { DnsRefinement(primary.config.key, it) }
        }
    } else {
        null
    }
    if (refinement != null) {
        total += refinement.step.cost
        total = total.copy(refinementAttempts = refinement.step.cost.attempts)
        omitted[refinement.step.config.key] = CompositeOmission.CONDITION_NOT_MET
    }
    val steps = selected.map { component ->
        val fallbackBytes = component.fallbackPayloadBytes ?: return@map component
        val extra = CompositeCost(attempts = 1, timeoutMillis = 0, payloadBytes = fallbackBytes, fallbackAttempts = 1)
        if (!total.fits(extra, budget)) return@map component
        total += extra
        component.copy(cost = component.cost + extra)
    }
    val components = profile.preset.probes.map { config ->
        CompositeComponent(
            key = config.key,
            name = config.name,
            group = profile.groups.firstOrNull { config.id in it.probeIds }?.name,
            networkControl = config.id in profile.networkControlProbeIds,
            extended = config.id in profile.extendedProbeIds,
        )
    }
    return PreparedCompositeRun(
        plan = CompositePlan(
            profileName = profile.name,
            mode = mode,
            components = components,
            cost = total,
            services = services.map { service ->
                service.copy(alternatives = service.alternatives.map { it.toSet() })
            },
            missingGroups = missingGroups.toList(),
        ),
        steps = steps,
        refinement = refinement,
        unmeasured = omitted.map { (key, reason) -> CompositeUnmeasured(key, reason) },
    )
}

private fun ProbeConfig.estimateComponent(): PlannedComponent {
    val dnsBytes = MAX_DNS_PAYLOAD_BYTES.toLong()
    val (host, reservedPayload, supportsFallback) = when (val probe = request) {
        is ProbeRequest.SystemDns -> Triple(null, 0L, false)
        is ProbeRequest.DirectDns -> Triple(probe.resolver.host, dnsBytes, probe.transport == DnsTransport.UDP)
        is ProbeRequest.DnsOverHttps -> Triple(probe.resolver.host, dnsBytes, false)
        is ProbeRequest.DnsOverTls -> Triple(probe.resolver.host, dnsBytes, false)
        is ProbeRequest.TcpConnect -> Triple(probe.endpoint.host, 0L, false)
        is ProbeRequest.TlsHandshake -> Triple(probe.endpoint.host, 0L, false)
        is ProbeRequest.Http -> Triple(probe.url.host, HTTP_RESERVED_PAYLOAD_BYTES, false)
        is ProbeRequest.IcmpEcho -> Triple(null, 0L, false)
    }
    // ICMP admission counts each ping process. Its unobservable OS internals are not a
    // separate grant or a claimed payload measurement.
    val resolvedByRunner = host != null && requiresBootstrap(host)
    val bootstrap = if (resolvedByRunner) 1 else 0
    val primary = (request as? ProbeRequest.IcmpEcho)?.packetCount ?: 1
    return PlannedComponent(
        config = this,
        cost = CompositeCost(
            attempts = primary + bootstrap,
            timeoutMillis = timeout.inWholeMilliseconds,
            payloadBytes = reservedPayload,
            bootstrapAttempts = bootstrap,
        ),
        fallbackPayloadBytes = reservedPayload.takeIf { supportsFallback || resolvedByRunner },
    )
}

private fun requiresBootstrap(host: String): Boolean {
    val normalized = normalizeHost(host.removeSurrounding("[", "]")) ?: return true
    return ':' !in normalized && !normalized.all { it.isDigit() || it == '.' }
}

private fun ProbeRequest.alternativeQuestion(): DnsQuestion? = when (this) {
    is ProbeRequest.DirectDns -> question
    is ProbeRequest.DnsOverHttps -> question
    is ProbeRequest.DnsOverTls -> question
    else -> null
}

private fun DnsQuestion.sameQuestion(other: DnsQuestion): Boolean {
    val name = normalizeHost(name) ?: return false
    return name == normalizeHost(other.name) && recordType == other.recordType
}

private fun CompositeCost.fits(other: CompositeCost, budget: AdmissionSeriesKind): Boolean =
    other.attempts <= budget.maxAttempts - attempts &&
        other.timeoutMillis <= budget.maxDuration.inWholeMilliseconds - timeoutMillis &&
        other.payloadBytes <= budget.maxPayloadBytes - payloadBytes

private operator fun CompositeCost.plus(other: CompositeCost): CompositeCost = CompositeCost(
    attempts = attempts + other.attempts,
    timeoutMillis = timeoutMillis + other.timeoutMillis,
    payloadBytes = payloadBytes + other.payloadBytes,
    bootstrapAttempts = bootstrapAttempts + other.bootstrapAttempts,
    fallbackAttempts = fallbackAttempts + other.fallbackAttempts,
    redirectAttempts = redirectAttempts + other.redirectAttempts,
    refinementAttempts = refinementAttempts + other.refinementAttempts,
)

private const val HTTP_RESERVED_PAYLOAD_BYTES = 64 * 1024L
