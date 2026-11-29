package io.github.chuck852.linksonda.ui.execution

import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.ui.checks.ProbeTestOutcome
import kotlinx.coroutines.flow.Flow

/**
 * UI boundary for executing checks. Null means the network engine is not connected in this build.
 * The coordinator is app-scoped; UI callbacks never create their own execution scope.
 */
data class ProbeExecutionActions(
    val runManualCheck: ((MonitoringProfile) -> Unit)? = null,
    val retry: ((ProfileId, ProbeConfig) -> Unit)? = null,
    val cancel: ((ProbeKey) -> Unit)? = null,
    val test: (suspend (ProfileId?, ProbeConfig) -> ProbeTestOutcome?)? = null,
    val observeRecent: ((ProbeKey, Int) -> Flow<List<ProbeResult>>)? = null,
    val cancelManual: ((ProfileId) -> Unit)? = null,
)
