package io.github.chuck852.linksonda.monitoring

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import androidx.annotation.MainThread
import io.github.chuck852.linksonda.domain.ProfileId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext

internal enum class MonitoringPhase { IDLE, STARTING, RUNNING, PAUSED, STOPPING, INTERRUPTED }

internal enum class MonitoringFailure { NO_ELIGIBLE_TARGETS, START_NOT_ALLOWED, SERVICE_ERROR }

internal data class MonitoringState(
    val phase: MonitoringPhase = MonitoringPhase.IDLE,
    val profileId: ProfileId? = null,
    val progress: MonitoringProgress = MonitoringProgress(),
    val notificationVisible: Boolean = true,
    val failure: MonitoringFailure? = null,
)

/** The application owns the commands and state. The foreground service owns the running job. */
internal class MonitoringController(
    context: Context,
    internal val scheduler: MonitoringScheduler,
    internal val network: StateFlow<MonitoringNetwork>,
    internal val selectedProfile: StateFlow<ProfileId?>,
    internal val eligibleProfiles: Flow<Set<ProfileId>> = emptyFlow(),
) {
    private data class StartRequest(val profileId: ProfileId, val token: String)

    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("monitoring-session", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(restingState())
    val state: StateFlow<MonitoringState> = mutableState.asStateFlow()

    private var pending: StartRequest? = null
    private var launchDispatched = false
    private var owner: MonitoringService? = null

    suspend fun start(profileId: ProfileId) = withContext(Dispatchers.Main.immediate) {
        if (pending != null || owner != null) return@withContext
        val request = StartRequest(profileId, UUID.randomUUID().toString())
        pending = request
        mutableState.value = MonitoringState(MonitoringPhase.STARTING, profileId, notificationVisible = notificationVisible())
        try {
            val eligible = scheduler.hasEligible(profileId)
            if (pending != request) return@withContext
            if (selectedProfile.value != profileId) {
                reject(request.token, MonitoringFailure.START_NOT_ALLOWED)
            } else if (!eligible) {
                reject(request.token, MonitoringFailure.NO_ELIGIBLE_TARGETS)
            } else if (app.startForegroundService(MonitoringService.startIntent(app, request.token)) == null) {
                reject(request.token, MonitoringFailure.SERVICE_ERROR)
            } else {
                launchDispatched = true
            }
        } catch (cancelled: CancellationException) {
            if (!launchDispatched && pending == request) {
                pending = null
                mutableState.value = restingState()
            }
            throw cancelled
        } catch (_: SecurityException) {
            reject(request.token, MonitoringFailure.START_NOT_ALLOWED)
        } catch (_: IllegalStateException) {
            reject(request.token, MonitoringFailure.START_NOT_ALLOWED)
        } catch (_: Exception) {
            reject(request.token, MonitoringFailure.SERVICE_ERROR)
        }
    }

    @MainThread
    fun pause() {
        owner?.setPaused(true)
    }

    @MainThread
    fun resume() {
        owner?.setPaused(false)
    }

    @MainThread
    fun stop() {
        if (owner != null) {
            owner?.requestStop()
        } else if (pending != null) {
            if (launchDispatched) {
                // Android must still deliver and promote the already accepted FGS start.
                mutableState.value = mutableState.value.copy(phase = MonitoringPhase.STOPPING)
            } else {
                pending = null
                mutableState.value = restingState()
            }
        } else if (mutableState.value.phase == MonitoringPhase.INTERRUPTED) {
            val cleared = writeMarker(null)
            mutableState.value = restingState(if (cleared) null else MonitoringFailure.SERVICE_ERROR)
        }
    }

    @MainThread
    fun refreshNotificationVisibility() {
        mutableState.value = mutableState.value.copy(notificationVisible = notificationVisible())
    }

    @MainThread
    internal fun attach(service: MonitoringService, token: String): ProfileId? {
        val request = pending?.takeIf { it.token == token } ?: return null
        if (owner != null) return null
        pending = null
        launchDispatched = false
        if (mutableState.value.phase == MonitoringPhase.STOPPING || selectedProfile.value != request.profileId) {
            mutableState.value = restingState()
            return null
        }
        if (!writeMarker(request.profileId)) {
            mutableState.value = restingState(MonitoringFailure.SERVICE_ERROR)
            return null
        }
        owner = service
        mutableState.value = MonitoringState(
            phase = MonitoringPhase.RUNNING,
            profileId = request.profileId,
            progress = MonitoringProgress(network = network.value),
            notificationVisible = notificationVisible(),
        )
        return request.profileId
    }

    @MainThread
    internal fun reject(token: String, failure: MonitoringFailure) {
        if (pending?.token != token) return
        pending = null
        launchDispatched = false
        mutableState.value = restingState(failure)
    }

    @MainThread
    internal fun updatePhase(service: MonitoringService, phase: MonitoringPhase) {
        if (owner != service) return
        mutableState.value = mutableState.value.copy(phase = phase, notificationVisible = notificationVisible())
    }

    @MainThread
    internal fun reportProgress(service: MonitoringService, progress: MonitoringProgress) {
        if (owner == service && mutableState.value.phase in setOf(MonitoringPhase.RUNNING, MonitoringPhase.PAUSED)) {
            mutableState.value = mutableState.value.copy(progress = progress)
        }
    }

    @MainThread
    internal fun finish(service: MonitoringService, failure: MonitoringFailure?) {
        if (owner != service) return
        val cleared = writeMarker(null)
        mutableState.value = mutableState.value.copy(
            failure = if (cleared) failure else MonitoringFailure.SERVICE_ERROR,
        )
    }

    @MainThread
    internal fun detached(service: MonitoringService) {
        if (owner != service) return
        owner = null
        mutableState.value = restingState(mutableState.value.failure)
    }

    private fun restingState(failure: MonitoringFailure? = null): MonitoringState {
        val previous = preferences.getString(ACTIVE_PROFILE, null)?.takeIf(String::isNotBlank)?.let(::ProfileId)
        return MonitoringState(
            phase = if (previous != null) MonitoringPhase.INTERRUPTED else MonitoringPhase.IDLE,
            profileId = previous,
            notificationVisible = notificationVisible(),
            failure = failure,
        )
    }

    private fun notificationVisible(): Boolean {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(MonitoringService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("UseKtx") // Check the disk write before starting work or acknowledging a clean stop.
    private fun writeMarker(profileId: ProfileId?): Boolean =
        preferences.edit().putString(ACTIVE_PROFILE, profileId?.value).commit()

    private companion object {
        const val ACTIVE_PROFILE = "active_profile"
    }
}
