package io.github.chuck852.linksonda.execution

import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.ProbeKey

data class ProbeExecutionState(
    val currentNetwork: NetworkSnapshot?,
    val running: Set<ProbeKey>,
    val errors: Map<ProbeKey, String>,
)
