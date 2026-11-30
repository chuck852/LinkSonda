package io.github.chuck852.linksonda.ui.checks

import io.github.chuck852.linksonda.domain.AdmissionDecision
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.ProbeConfig
import io.github.chuck852.linksonda.domain.ProbeId
import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeResult
import io.github.chuck852.linksonda.domain.SkipReason
import kotlin.time.Duration

data class ProbeDraft(
    val config: ProbeConfig,
    val groupId: String,
    val groupName: String,
    val networkControl: Boolean = false,
) {
    init {
        require(groupId.isNotBlank() && groupName.isNotBlank())
    }
}

data class ProbeTestOutcome(
    val result: ProbeResult,
    val network: NetworkSnapshot?,
    val elapsed: Duration?,
    val isDemo: Boolean,
)

/**
 * Execution parameters captured when a test starts.
 *
 * A revision alone is not enough: an unsaved new probe keeps revision 1, and different unsaved
 * edits of a saved probe share the same incremented revision. Comparing the whole snapshot makes
 * sure the result disappears as soon as the request, timeout, or probe identity changes.
 */
data class ProbeExecutionSnapshot(
    val probeId: ProbeId,
    val request: ProbeRequest,
    val timeout: Duration,
) {
    companion object {
        fun of(config: ProbeConfig): ProbeExecutionSnapshot = ProbeExecutionSnapshot(
            probeId = config.id,
            request = config.request,
            timeout = config.timeout,
        )
    }
}

sealed interface ProbeEditorStatus {
    data object Running : ProbeEditorStatus
    data class TestCompleted(
        val snapshot: ProbeExecutionSnapshot,
        val test: ProbeTestOutcome,
    ) : ProbeEditorStatus
    data object TestFailed : ProbeEditorStatus
    data object TestDisabled : ProbeEditorStatus
    data object SaveFailed : ProbeEditorStatus
}

data class ProbeEditorAdmission(
    val decision: AdmissionDecision,
    val effectiveInterval: Duration?,
    val operationQualified: Boolean,
)

data class ProbeEditorAvailability(
    val manual: ProbeEditorAdmission,
    val background: ProbeEditorAdmission,
    val blockReason: SkipReason? = null,
)

/** Storage, test execution and read-only request assessment for the draft. */
data class ProbeEditorActions(
    val onSave: (suspend (ProbeDraft) -> ProbeConfig?)? = null,
    val onTest: (suspend (ProbeConfig) -> ProbeTestOutcome)? = null,
    val assess: (suspend (ProbeConfig) -> ProbeEditorAvailability)? = null,
)

/** Hide a completed test when the draft no longer has the tested execution parameters. */
fun ProbeEditorStatus.forConfiguration(config: ProbeConfig?): ProbeEditorStatus? = when (this) {
    is ProbeEditorStatus.TestCompleted ->
        takeIf { config != null && ProbeExecutionSnapshot.of(config) == snapshot }
    else -> this
}
