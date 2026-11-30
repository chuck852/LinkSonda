package io.github.chuck852.linksonda.monitoring

import io.github.chuck852.linksonda.domain.DiagnosticSession
import io.github.chuck852.linksonda.domain.MonitoringProfile
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeOutcome
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.ProfileDefaults
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.domain.RestrictionReason
import io.github.chuck852.linksonda.domain.SkipReason
import io.github.chuck852.linksonda.network.AdmissionSeries
import io.github.chuck852.linksonda.network.AdmissionSeriesKind
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

internal data class MonitoringNetwork(val sessionId: String? = null, val knownOffline: Boolean = false)

internal data class MonitoringProgress(
    val network: MonitoringNetwork = MonitoringNetwork(),
    val skippedIntervals: Long = 0,
    val lastSkip: SkipReason? = null,
    val lastRestricted: RestrictionReason? = null,
    val nextAllowedAt: Instant? = null,
)

/** Scheduling is passive until a foreground session owns [run]. Admission stays in the gateway. */
internal class MonitoringScheduler(
    private val elapsedMillis: () -> Long,
    private val jitterMillis: (Long) -> Long,
    private val loadProfile: suspend (ProfileId) -> MonitoringProfile?,
    private val isApproved: (ProbeConfig) -> Boolean,
    private val runProbe: suspend (ProfileId, ProbeConfig, String) -> ProbeResult?,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val openDiagnosticSession: ((MonitoringProfile, String) -> DiagnosticSession?)? = null,
    private val runDiagnosticProbe: (suspend (ProfileId, ProbeConfig, String, DiagnosticSession) -> ProbeResult?)? = null,
) {
    suspend fun hasEligible(profileId: ProfileId): Boolean =
        loadProfile(profileId)?.let { eligibleProbes(it).isNotEmpty() } == true

    /** A pause cancels owned operations and suspends the clock. Resume starts one new cadence. */
    suspend fun run(
        profileId: ProfileId,
        paused: StateFlow<Boolean>,
        network: StateFlow<MonitoringNetwork>,
        onProgress: (MonitoringProgress) -> Unit,
    ) = coroutineScope {
        val progress = MutableStateFlow(MonitoringProgress(network = network.value))
        val finished = CompletableDeferred<Unit>()
        val networkUpdates = launch { network.collect { current -> progress.update { it.copy(network = current) } } }
        val progressUpdates = launch { progress.collect { onProgress(it) } }
        val cycles = launch {
            paused.collectLatest {
                if (!it) {
                    runActive(profileId, network, progress)
                    finished.complete(Unit)
                }
            }
        }
        try {
            finished.await()
        } finally {
            cycles.cancel()
            progressUpdates.cancel()
            networkUpdates.cancel()
        }
    }

    private suspend fun runActive(
        profileId: ProfileId,
        network: StateFlow<MonitoringNetwork>,
        progress: MutableStateFlow<MonitoringProgress>,
    ) {
        val initial = loadProfile(profileId) ?: return
        if (eligibleProbes(initial).isEmpty()) return
        var interval = initial.schedule.interval.inWholeMilliseconds
        var observed = network.value
        var deadline = deadlineAfter(initialJitter(interval))

        while (currentCoroutineContext().isActive) {
            awaitDeadlineOrNetwork(deadline, observed, network)
            val now = elapsedMillis()
            val currentNetwork = network.value
            if (currentNetwork != observed) {
                if (now >= deadline) addSkipped(progress, missedIntervals(now, deadline, interval) + 1)
                observed = currentNetwork
                deadline = deadlineAfter(if (observed.sessionId == null) 0 else HANDOFF_SETTLE_MILLIS)
                continue
            }
            if (now < deadline) continue

            val profile = loadProfile(profileId) ?: return
            val approved = eligibleProbes(profile)
            if (approved.isEmpty()) return
            if (network.value != observed) continue

            val startedAt = elapsedMillis()
            addSkipped(progress, missedIntervals(startedAt, deadline, interval))
            interval = profile.schedule.interval.inWholeMilliseconds
            deadline = deadlineAfter(interval)
            val expectedSession = observed.sessionId
            if (expectedSession == null) {
                // Network presence is reported separately from the last observed admission
                // decision. Losing connectivity does not clear the stored cooldown in the UI.
                addSkipped(progress, 1)
                continue
            }
            withContext(AdmissionSeries(AdmissionSeriesKind.PERIODIC)) {
                runCycle(profile, approved, expectedSession, network, interval, startedAt, progress)
            }
        }
    }

    private suspend fun runCycle(
        profile: MonitoringProfile,
        approved: List<ProbeConfig>,
        expectedSession: String,
        network: StateFlow<MonitoringNetwork>,
        interval: Long,
        startedAt: Long,
        progress: MutableStateFlow<MonitoringProgress>,
    ) = coroutineScope {
        val diagnostic = openDiagnosticSession?.let { open -> open(profile, expectedSession) ?: return@coroutineScope }
        val queue = Channel<ProbeConfig>(Channel.RENDEZVOUS)
        fun isCurrentCycle() = network.value.sessionId == expectedSession && elapsedMillis() - startedAt < interval
        launch {
            val spacing = (interval / approved.size / 4).coerceIn(1, MAX_SLOT_SPACING_MILLIS)
            try {
                for ((index, config) in approved.withIndex()) {
                    if (index != 0) wait(spacing + jitter(spacing / 2))
                    if (!isCurrentCycle()) break
                    queue.send(config)
                }
            } finally {
                queue.close()
            }
        }
        repeat(minOf(profile.schedule.maxConcurrentProbes, ProfileDefaults.MAX_CONCURRENT_PROBES, approved.size)) {
            launch {
                for (candidate in queue) {
                    if (!isCurrentCycle()) continue
                    val saved = loadProfile(profile.id) ?: continue
                    val config = saved.preset.probes.firstOrNull { it.key == candidate.key } ?: continue
                    if (config.id in saved.disabledProbeIds || saved.schedule != profile.schedule ||
                        !isApproved(config) || !isCurrentCycle()
                    ) continue
                    val result = if (diagnostic != null && runDiagnosticProbe != null) {
                        runDiagnosticProbe.invoke(profile.id, config, expectedSession, diagnostic)
                    } else {
                        runProbe(profile.id, config, expectedSession)
                    } ?: continue
                    if (network.value.sessionId == expectedSession) recordProgress(progress, result)
                }
            }
        }
    }

    private fun eligibleProbes(profile: MonitoringProfile): List<ProbeConfig> =
        profile.preset.probes.filter { it.id !in profile.disabledProbeIds && isApproved(it) }

    private suspend fun awaitDeadlineOrNetwork(
        deadline: Long,
        observed: MonitoringNetwork,
        network: StateFlow<MonitoringNetwork>,
    ) {
        val remaining = deadline - elapsedMillis()
        if (remaining <= 0 || network.value != observed) return
        coroutineScope {
            val timer = async { wait(remaining) }
            val change = async { network.first { it != observed } }
            try {
                select<Unit> {
                    timer.onAwait { }
                    change.onAwait { }
                }
            } finally {
                timer.cancel()
                change.cancel()
            }
        }
    }

    private fun initialJitter(interval: Long): Long = jitter(minOf(interval / 10, MAX_INITIAL_JITTER_MILLIS))

    private fun jitter(maximum: Long): Long =
        if (maximum == 0L) 0 else jitterMillis(maximum).coerceIn(0, maximum)

    private fun deadlineAfter(milliseconds: Long): Long {
        val now = elapsedMillis().coerceAtLeast(0)
        return now + milliseconds.coerceAtMost(Long.MAX_VALUE - now)
    }

    private fun missedIntervals(now: Long, deadline: Long, interval: Long): Long =
        (now - deadline).coerceAtLeast(0) / interval

    private fun addSkipped(progress: MutableStateFlow<MonitoringProgress>, count: Long) {
        if (count <= 0) return
        progress.update {
            it.copy(skippedIntervals = it.skippedIntervals + count.coerceAtMost(Long.MAX_VALUE - it.skippedIntervals))
        }
    }

    private fun recordProgress(progress: MutableStateFlow<MonitoringProgress>, result: ProbeResult) {
        progress.update {
            when (result) {
                is ProbeResult.Skipped -> it.copy(
                    lastSkip = result.reason,
                    lastRestricted = null,
                    nextAllowedAt = result.nextAllowedAt,
                )
                is ProbeResult.Completed -> {
                    val restricted = result.outcome as? ProbeOutcome.Restricted
                    // The server's Retry-After is not the gate's effective cooldown.
                    it.copy(lastSkip = null, lastRestricted = restricted?.reason, nextAllowedAt = null)
                }
            }
        }
    }

    private companion object {
        const val MAX_INITIAL_JITTER_MILLIS = 1_000L
        const val HANDOFF_SETTLE_MILLIS = 1_000L
        const val MAX_SLOT_SPACING_MILLIS = 250L
    }
}
