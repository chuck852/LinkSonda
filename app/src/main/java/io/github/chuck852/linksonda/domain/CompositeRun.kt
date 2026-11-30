package io.github.chuck852.linksonda.domain

import java.time.Instant
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable

@Serializable
data class ProfileTemplateLink(
    val id: String,
    val version: Int,
    val components: Map<String, ProbeId>,
)

enum class CompositeRunMode { BASIC, EXTENDED }

@Serializable
data class CompositeComponent(
    val key: ProbeKey,
    val name: String,
    val group: String?,
    val networkControl: Boolean,
    val extended: Boolean = false,
)

@Serializable
data class CompositeCost(
    val attempts: Int,
    val timeoutMillis: Long,
    val payloadBytes: Long,
    val bootstrapAttempts: Int = 0,
    val fallbackAttempts: Int = 0,
    val redirectAttempts: Int = 0,
    val refinementAttempts: Int = 0,
)

/** Each alternative names the components required along one way to reach a service. */
@Serializable
data class CompositeServiceDependency(
    val service: String,
    val sourceUrl: String,
    val alternatives: List<Set<ProbeKey>>,
)

@Serializable
data class CompositePlan(
    val profileName: String,
    val mode: CompositeRunMode,
    val components: List<CompositeComponent>,
    val cost: CompositeCost,
    val services: List<CompositeServiceDependency> = emptyList(),
    val missingGroups: List<String> = emptyList(),
)

enum class CompositeRunState { RUNNING, COMPLETED, CANCELLED, NETWORK_CHANGED, INTERRUPTED }

enum class CompositeOmission {
    DISABLED, EXTENDED_ONLY, PLAN_LIMIT, CONDITION_NOT_MET, CANCELLED,
    NETWORK_CHANGED, EXECUTOR_LOST, BUSY, ERROR,
}

@Serializable
data class CompositeUnmeasured(val key: ProbeKey, val reason: CompositeOmission)

@Serializable
data class CompositeRunRecord(
    val session: DiagnosticSession,
    val plan: CompositePlan,
    val state: CompositeRunState,
    @Contextual val finishedAt: Instant? = null,
    val unmeasured: List<CompositeUnmeasured> = emptyList(),
)

data class CompositeRun(val record: CompositeRunRecord, val results: List<ProbeResult>)

interface CompositeRunStore {
    suspend fun save(record: CompositeRunRecord)
}
