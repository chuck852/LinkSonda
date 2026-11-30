package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.ProbeAdmission
import io.github.chuck852.linksonda.domain.ProbeAdmissionGate
import io.github.chuck852.linksonda.domain.ProbeAttempt
import io.github.chuck852.linksonda.domain.ProbeExecutionTarget
import io.github.chuck852.linksonda.domain.ProbeMode
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext

// Maximum DNS response, query (header + name + type/class), and both TCP length fields.
internal const val MAX_DNS_PAYLOAD_BYTES = 65_535 + 271 + 4

internal enum class AdmissionSeriesKind(
    val maxAttempts: Int,
    val maxDuration: Duration,
    val maxPayloadBytes: Int,
) {
    MANUAL_RUN(6, 45.seconds, 4 * MAX_DNS_PAYLOAD_BYTES),
    REFINEMENT(3, 20.seconds, 2 * MAX_DNS_PAYLOAD_BYTES),
    PERIODIC(6, 30.seconds, 4 * MAX_DNS_PAYLOAD_BYTES),
    OWN_RESOURCE(3, 30.seconds, 2 * MAX_DNS_PAYLOAD_BYTES),
}

internal class AdmissionSeries(
    val kind: AdmissionSeriesKind,
    timeSource: TimeSource = TimeSource.Monotonic,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AdmissionSeries>

    val id: String = UUID.randomUUID().toString()
    private val started = timeSource.markNow()

    fun permits(mode: ProbeMode): Boolean = when (kind) {
        AdmissionSeriesKind.MANUAL_RUN, AdmissionSeriesKind.REFINEMENT -> mode == ProbeMode.MANUAL
        AdmissionSeriesKind.PERIODIC -> mode == ProbeMode.BACKGROUND
        AdmissionSeriesKind.OWN_RESOURCE -> true
    }

    fun remaining(): Duration = (kind.maxDuration - started.elapsedNow()).coerceAtLeast(Duration.ZERO)

    fun expired(): Boolean = remaining() == Duration.ZERO
}

/** Further constrains one operation inside the same shared diagnostic series. */
internal class AdmissionStepBudget(
    val maxAttempts: Int,
    val maxPayloadBytes: Long,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AdmissionStepBudget>
}

internal suspend fun ProbeAdmissionGate.authorizeExecution(
    target: ProbeExecutionTarget,
    mode: ProbeMode,
    series: AdmissionSeries?,
): AdmissionDecision = if (this is AdmissionController && series != null) {
    authorizeInSeries(target, mode, series)
} else {
    authorizeExecution(target, mode)
}

internal suspend fun ProbeAdmissionGate.scoped(
    target: ProbeExecutionTarget,
    mode: ProbeMode,
    series: AdmissionSeries?,
): ProbeAdmission = if (this is AdmissionController && series != null) {
    scopedInSeries(target, mode, series, currentCoroutineContext()[AdmissionStepBudget])
} else {
    scoped(target, mode)
}

/** Gate an operation before any bootstrap without counting a separate connection. */
internal suspend fun ProbeAdmission.verifyOperation(attempt: ProbeAttempt): AdmissionDecision =
    if (this is AdmissionAccounting) checkOperation(attempt) else authorize(attempt)

/** Report application payload observed by the runner, once per invocation. */
internal suspend fun ProbeAdmission.recordTransfer(sentBytes: Long?, receivedBytes: Long?) {
    if (this is AdmissionAccounting) recordObservedBytes(sentBytes, receivedBytes)
}

internal interface AdmissionAccounting {
    suspend fun checkOperation(attempt: ProbeAttempt): AdmissionDecision
    suspend fun recordObservedBytes(sentBytes: Long?, receivedBytes: Long?)
}
