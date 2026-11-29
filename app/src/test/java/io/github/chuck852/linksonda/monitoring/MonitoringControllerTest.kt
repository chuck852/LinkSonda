package io.github.chuck852.linksonda.monitoring

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.ProfileId
import io.github.chuck852.linksonda.storage.StorageFixtures
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MonitoringControllerTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val profileId = StorageFixtures.profileId
    private val selectedProfile = MutableStateFlow<ProfileId?>(profileId)
    private val network = MutableStateFlow(MonitoringNetwork(sessionId = "wifi"))

    @Test
    fun repeatedStartAndRepeatedStateCollectionKeepOneForegroundStart() = runBlocking {
        val controller = controller()
        controller.start(profileId)
        controller.start(profileId)
        assertEquals(MonitoringPhase.STARTING, controller.state.first().phase)
        val launched = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(MonitoringService::class.java.name, launched.component?.className)
        assertNull(shadowOf(app).nextStartedService)

        val service = MonitoringService()
        assertEquals(profileId, controller.attach(service, launched.requestToken()))
        repeat(2) { assertEquals(MonitoringPhase.RUNNING, controller.state.first().phase) }
        controller.start(profileId)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(MonitoringPhase.RUNNING, controller.state.value.phase)
    }

    @Test
    fun noApprovedTargetsRejectsBeforeStartingForegroundService() = runBlocking {
        val controller = controller(approved = false)
        controller.start(profileId)

        assertEquals(MonitoringPhase.IDLE, controller.state.value.phase)
        assertEquals(MonitoringFailure.NO_ELIGIBLE_TARGETS, controller.state.value.failure)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun aPlatformLaunchFailureClearsStartingState() = runBlocking {
        val blockedContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("foreground service start denied")
        }
        val controller = controller(context = blockedContext)
        controller.start(profileId)

        assertEquals(MonitoringPhase.IDLE, controller.state.value.phase)
        assertEquals(MonitoringFailure.START_NOT_ALLOWED, controller.state.value.failure)
    }

    @Test
    fun aPreviouslyPromotedSessionIsInterruptedOnProcessRecreationAndCleanStopClearsMarker() = runBlocking {
        val controller = controller()
        val service = MonitoringService()
        controller.start(profileId)
        val launched = requireNotNull(shadowOf(app).nextStartedService)
        assertNotNull(controller.attach(service, launched.requestToken()))

        val reopened = controller()
        assertEquals(MonitoringPhase.INTERRUPTED, reopened.state.value.phase)
        assertEquals(profileId, reopened.state.value.profileId)
        assertNull(shadowOf(app).nextStartedService)

        controller.finish(service, failure = null)
        controller.detached(service)
        assertEquals(MonitoringPhase.IDLE, controller().state.value.phase)
    }

    @Test
    fun notificationDenialKeepsAnExplicitlyStartedSessionActive() = runBlocking {
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = controller()
        controller.start(profileId)
        val launched = requireNotNull(shadowOf(app).nextStartedService)

        assertNotNull(controller.attach(MonitoringService(), launched.requestToken()))
        assertEquals(MonitoringPhase.RUNNING, controller.state.value.phase)
        assertFalse(controller.state.value.notificationVisible)
    }

    private fun controller(context: Context = app, approved: Boolean = true): MonitoringController =
        MonitoringController(
            context,
            MonitoringScheduler(
                elapsedMillis = { 0L },
                jitterMillis = { 0L },
                loadProfile = { StorageFixtures.profile() },
                isApproved = { approved },
                runProbe = { _, _, _ -> error("Controller tests never run a probe") },
            ),
            network,
            selectedProfile,
        )

    private fun Intent.requestToken(): String = requireNotNull(getStringExtra("monitoring_token"))
}
