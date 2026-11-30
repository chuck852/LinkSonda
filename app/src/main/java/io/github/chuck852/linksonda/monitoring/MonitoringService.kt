package io.github.chuck852.linksonda.monitoring

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.annotation.MainThread
import androidx.core.app.ServiceCompat
import io.github.chuck852.linksonda.LinkSondaApplication
import io.github.chuck852.linksonda.MainActivity
import io.github.chuck852.linksonda.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Service lifetime is the cancellation boundary for all scheduled, but no manual, probes. */
class MonitoringService : Service() {
    private val controller get() = (application as LinkSondaApplication).monitoring
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val paused = MutableStateFlow(false)
    private var token: String? = null
    private var session: Job? = null
    private var profileWatcher: Job? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val incomingToken = intent?.getStringExtra(EXTRA_TOKEN)
        when {
            intent?.action == ACTION_START && incomingToken != null -> startSession(incomingToken, startId)
            token != null && incomingToken == token -> when (intent?.action) {
                ACTION_PAUSE -> setPaused(true)
                ACTION_RESUME -> setPaused(false)
                ACTION_STOP -> requestStop()
                else -> Unit
            }
            token == null -> stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun startSession(requestToken: String, startId: Int) {
        if (token != null) return
        try {
            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(requestToken, false), serviceType)
        } catch (_: SecurityException) {
            controller.reject(requestToken, MonitoringFailure.START_NOT_ALLOWED)
            stopSelfResult(startId)
            return
        } catch (_: IllegalStateException) {
            controller.reject(requestToken, MonitoringFailure.START_NOT_ALLOWED)
            stopSelfResult(startId)
            return
        } catch (_: IllegalArgumentException) {
            controller.reject(requestToken, MonitoringFailure.SERVICE_ERROR)
            stopSelfResult(startId)
            return
        }
        val profileId = controller.attach(this, requestToken)
        if (profileId == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            return
        }
        token = requestToken
        paused.value = false
        val ownedSession = scope.launch(start = CoroutineStart.LAZY) {
            val failure = try {
                withContext(Dispatchers.Default) {
                    controller.scheduler.run(profileId, paused, controller.network) { progress ->
                        scope.launch { controller.reportProgress(this@MonitoringService, progress) }
                    }
                }
                MonitoringFailure.NO_ELIGIBLE_TARGETS
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                MonitoringFailure.SERVICE_ERROR
            }
            // Let the scheduler's own Job complete before clearing the durable session marker.
            requestStop(failure, cancelOwned = false)
        }
        session = ownedSession
        profileWatcher = scope.launch {
            // The selection flow may change independently of profile edits.
            val selected = launch {
                controller.selectedProfile.first { it != profileId }
                requestStop()
            }
            try {
                controller.eligibleProfiles.first { profileId !in it }
                requestStop(MonitoringFailure.NO_ELIGIBLE_TARGETS)
            } finally {
                selected.cancel()
            }
        }
        ownedSession.start()
    }

    @MainThread
    internal fun setPaused(value: Boolean) {
        val currentToken = token ?: return
        if (stopping || paused.value == value) return
        paused.value = value
        controller.updatePhase(this, if (value) MonitoringPhase.PAUSED else MonitoringPhase.RUNNING)
        // Android can hide the ongoing notification when permission is declined or revoked.
        // The foreground service and Activity controls remain usable in that case.
        if (controller.state.value.notificationVisible) {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(currentToken, value))
            } catch (_: SecurityException) {
                controller.refreshNotificationVisibility()
            }
        }
    }

    @MainThread
    internal fun requestStop(failure: MonitoringFailure? = null, cancelOwned: Boolean = true) {
        if (token == null || stopping) return
        stopping = true
        controller.updatePhase(this, MonitoringPhase.STOPPING)
        profileWatcher?.cancel()
        val ownedSession = session
        // A normal scheduler return has no outstanding children. For a command, cancel first.
        if (cancelOwned) ownedSession?.cancel()
        scope.launch {
            ownedSession?.join()
            controller.finish(this@MonitoringService, failure)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        controller.detached(this)
        super.onDestroy()
    }

    private fun notification(sessionToken: String, isPaused: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.monitoring_service_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleTitle = if (isPaused) R.string.monitoring_service_resume else R.string.monitoring_service_pause
        val toggleAction = if (isPaused) ACTION_RESUME else ACTION_PAUSE
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_linksonda)
            .setContentTitle(getString(R.string.monitoring_service_title))
            .setContentText(getString(if (isPaused) R.string.monitoring_service_paused else R.string.monitoring_service_running))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(toggleTitle), command(toggleAction, sessionToken)).build())
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.monitoring_service_stop),
                    command(ACTION_STOP, sessionToken),
                ).build(),
            )
            .build()
    }

    private fun command(action: String, sessionToken: String): PendingIntent = PendingIntent.getService(
        this,
        0,
        Intent(this, MonitoringService::class.java)
            .setAction(action)
            .setData(Uri.fromParts("linksonda-monitoring", sessionToken, null))
            .putExtra(EXTRA_TOKEN, sessionToken),
        PendingIntent.FLAG_IMMUTABLE,
    )

    internal companion object {
        private const val ACTION_START = "io.github.chuck852.linksonda.monitoring.START"
        private const val ACTION_PAUSE = "io.github.chuck852.linksonda.monitoring.PAUSE"
        private const val ACTION_RESUME = "io.github.chuck852.linksonda.monitoring.RESUME"
        private const val ACTION_STOP = "io.github.chuck852.linksonda.monitoring.STOP"
        private const val EXTRA_TOKEN = "monitoring_token"
        private const val NOTIFICATION_ID = 2701
        const val CHANNEL_ID = "monitoring_session"

        fun startIntent(context: Context, requestToken: String): Intent =
            Intent(context, MonitoringService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TOKEN, requestToken)
    }
}
