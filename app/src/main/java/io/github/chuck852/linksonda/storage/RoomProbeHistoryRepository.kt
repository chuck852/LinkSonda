package io.github.chuck852.linksonda.storage

import io.github.chuck852.linksonda.domain.MeasurementPoint
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.ProbeContext
import io.github.chuck852.linksonda.domain.ProbeFreshness
import io.github.chuck852.linksonda.domain.ProbeHistoryRepository
import io.github.chuck852.linksonda.domain.ProbeHistoryState
import io.github.chuck852.linksonda.domain.ProbeKey
import io.github.chuck852.linksonda.domain.ProbeLifecycle
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProbeState
import io.github.chuck852.linksonda.domain.ProbeStatus
import io.github.chuck852.linksonda.domain.SkipReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Room-backed read model: exact [ProbeKey] and network, with pre-network skips kept separate. */
class RoomProbeHistoryRepository(
    private val database: LinkSondaDatabase,
    private val localPoint: MeasurementPoint? = null,
) : ProbeHistoryRepository {
    private val resultDao = database.probeResultDao()

    override fun observeState(
        keys: Set<ProbeKey>,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
    ): Flow<Map<ProbeKey, ProbeHistoryState>> {
        if (keys.isEmpty()) return flowOf(emptyMap())
        return combine(keys.map { key -> observeState(key, networkId, includeNetworkless) }) { states ->
            states.associateBy { it.current.context.probe }
        }
    }

    override fun observeRecent(
        key: ProbeKey,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
        limit: Int,
    ): Flow<List<ProbeResult>> {
        val safeLimit = limit.coerceAtLeast(0)
        return observeRows(key, networkId, includeNetworkless, safeLimit)
            .map { rows -> rows.sortedByDescending { it.recordedAt }.take(safeLimit) }
    }

    private fun observeState(
        key: ProbeKey,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
    ): Flow<ProbeHistoryState> {
        val completed = latestCompleted(key, networkId)
        val skipped = latestSkipped(key, networkId)
        if (networkId == null || !includeNetworkless) {
            return combine(completed, skipped) { latestCompleted, latestSkipped ->
                historyState(key, networkId, latestCompleted, latestSkipped, networklessSkipped = null)
            }
        }
        val networkless = latestNetworklessSkip(key)
        return combine(completed, skipped, networkless) { latestCompleted, latestSkipped, networklessSkipped ->
            historyState(key, networkId, latestCompleted, latestSkipped, networklessSkipped)
        }
    }

    private fun latestCompleted(key: ProbeKey, networkId: NetworkId?): Flow<ProbeResult.Completed?> =
        resultDao.observeLatestCompleted(key.id.value, key.revision.value, networkId?.value, localPoint?.id)
            .map { it?.result as? ProbeResult.Completed }

    private fun latestSkipped(key: ProbeKey, networkId: NetworkId?): Flow<ProbeResult.Skipped?> =
        resultDao.observeLatestSkipped(key.id.value, key.revision.value, networkId?.value, localPoint?.id)
            .map { it?.result as? ProbeResult.Skipped }

    private fun latestNetworklessSkip(key: ProbeKey): Flow<ProbeResult.Skipped?> =
        resultDao.observeLatestNetworklessSkip(key.id.value, key.revision.value, localPoint?.id)
            .map { it?.result as? ProbeResult.Skipped }
                .map { skipped ->
                    skipped?.takeIf {
                        it.context.networkId == null && it.reason in PRE_NETWORK_SKIP_REASONS
                    }
                }

    private fun observeRows(
        key: ProbeKey,
        networkId: NetworkId?,
        includeNetworkless: Boolean,
        limit: Int? = null,
    ): Flow<List<ProbeResult>> {
        val current = rows(key, networkId, limit)
        // With no current network the networkless rows are the current set, so they must not be added twice.
        if (networkId == null || !includeNetworkless) return current
        return combine(current, rows(key, networkId = null, limit)) { currentRows, networklessRows ->
            currentRows + networklessRows
        }
    }

    private fun rows(key: ProbeKey, networkId: NetworkId?, limit: Int? = null): Flow<List<ProbeResult>> {
        val entities = if (limit == null) {
            resultDao.observe(key.id.value, key.revision.value, networkId?.value, localPoint?.id)
        } else {
            resultDao.observeLimited(key.id.value, key.revision.value, networkId?.value, limit, localPoint?.id)
        }
        return entities.map { rows -> rows.map { it.result } }
    }

    private fun historyState(
        key: ProbeKey,
        networkId: NetworkId?,
        completed: ProbeResult.Completed?,
        skipped: ProbeResult.Skipped?,
        networklessSkipped: ProbeResult.Skipped?,
    ): ProbeHistoryState {
        val context = completed?.context ?: skipped?.context ?: ProbeContext(key, networkId)
        return ProbeHistoryState(
            current = ProbeState(
                context = context,
                status = completed.toStatus(),
                lifecycle = ProbeLifecycle.IDLE,
                freshness = if (completed == null) ProbeFreshness.MISSING else ProbeFreshness.FRESH,
                lastCompleted = completed,
                lastSkipped = skipped,
            ),
            networklessSkipped = networklessSkipped,
        )
    }

    private fun ProbeResult.Completed?.toStatus(): ProbeStatus = when (this?.outcome) {
        is ProbeOutcome.Matched -> ProbeStatus.UP
        is ProbeOutcome.Failed -> ProbeStatus.DOWN
        is ProbeOutcome.Inconclusive, is ProbeOutcome.Restricted -> ProbeStatus.PENDING
        null -> ProbeStatus.UNKNOWN
    }

    private companion object {
        val PRE_NETWORK_SKIP_REASONS = setOf(SkipReason.UNSUPPORTED, SkipReason.NO_NETWORK)
    }
}
