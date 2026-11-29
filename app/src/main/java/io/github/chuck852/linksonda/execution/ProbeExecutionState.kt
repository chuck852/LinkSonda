package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProfileId

data class ProbeExecutionState(
    val currentNetwork: NetworkSnapshot?,
    val running: Set<ProbeKey>,
    val errors: Map<ProbeKey, String>,
    val manualRunning: Map<ProbeKey, ProfileId> = emptyMap(),
) {
    fun manualRunningFor(profileId: ProfileId): Set<ProbeKey> =
        manualRunning.filterValues { it == profileId }.keys
}
