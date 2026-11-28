package io.github.chuck852.linksonda.ui.execution

import androidx.lifecycle.ViewModel
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeExecutionOutcome
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeMode
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.execution.ProbeExecutionCoordinator
import kotlinx.coroutines.flow.Flow

class ProbeExecutionViewModel(
    private val coordinator: ProbeExecutionCoordinator,
) : ViewModel() {
    val state = coordinator.state

    fun run(profile: MonitoringProfile, mode: ProbeMode = ProbeMode.MANUAL) =
        coordinator.run(profile, mode)

    fun retry(config: ProbeConfig, mode: ProbeMode = ProbeMode.MANUAL) =
        coordinator.retry(config, mode)

    fun cancel(key: ProbeKey) = coordinator.cancel(key)

    suspend fun test(config: ProbeConfig): ProbeExecutionOutcome =
        coordinator.test(config)

    fun observeState(keys: Set<ProbeKey>): Flow<Map<ProbeKey, ProbeHistoryState>> =
        coordinator.observeState(keys)

    fun observeRecent(key: ProbeKey, limit: Int = 50): Flow<List<ProbeResult>> =
        coordinator.observeRecent(key, limit)
}
