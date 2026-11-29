package io.github.chuck852.linksonda

import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.network.ProbeExecutionService
import io.github.chuck852.linksonda.storage.RoomProbeHistoryRepository
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProbeExecutionWiringTest {
    @Test
    fun applicationExposesOneExecutionGraph() {
        val application = ApplicationProvider.getApplicationContext<LinkSondaApplication>()

        assertNotNull(application.probeExecutionGateway)
        assertNotNull(application.probeHistoryRepository)
        assertNotNull(application.probeExecutionCoordinator)
        assertTrue(application.probeExecutionGateway is ProbeExecutionService)
        assertTrue(application.probeHistoryRepository is RoomProbeHistoryRepository)
    }
}
