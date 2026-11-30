package io.github.chuck852.linksonda.domain

internal data class ProbeAvailability(
    val confirmedStatus: ProbeStatus,
    val evidenceFreshness: ProbeFreshness,
    val enabled: Boolean = true,
)

internal data class ProbeAvailabilitySummary(
    val status: AggregateStatus,
    val enabledCount: Int,
    val upCount: Int,
    val downCount: Int,
    val evidenceFreshness: ProbeFreshness,
) {
    val unknownCount: Int get() = enabledCount - upCount - downCount
}

/**
 * Summarizes configured expectations over the supplied profile, group, or protocol scope.
 * Partial coverage and mixed confirmed outcomes both produce PARTIAL; the counts distinguish them.
 * Confirmation and evidence age belong to the reducer, independently of the latest raw result.
 */
internal fun aggregateProbeAvailability(probes: Iterable<ProbeAvailability>): ProbeAvailabilitySummary {
    val enabled = probes.filter { it.enabled }
    val fresh = enabled.filter { it.evidenceFreshness == ProbeFreshness.FRESH }
    val up = fresh.count { it.confirmedStatus == ProbeStatus.UP }
    val down = fresh.count { it.confirmedStatus == ProbeStatus.DOWN }
    val status = when {
        up + down == 0 -> AggregateStatus.UNKNOWN
        up == enabled.size -> AggregateStatus.AVAILABLE
        down == enabled.size -> AggregateStatus.UNAVAILABLE
        else -> AggregateStatus.PARTIAL
    }
    val freshness = when {
        enabled.any { it.evidenceFreshness == ProbeFreshness.STALE } -> ProbeFreshness.STALE
        enabled.isNotEmpty() && fresh.size == enabled.size -> ProbeFreshness.FRESH
        else -> ProbeFreshness.MISSING
    }
    return ProbeAvailabilitySummary(status, enabled.size, up, down, freshness)
}
