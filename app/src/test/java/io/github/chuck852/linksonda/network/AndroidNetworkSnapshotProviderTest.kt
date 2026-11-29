package io.github.chuck852.linksonda.network

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class AndroidNetworkSnapshotProviderTest {
    @Test
    fun captureBeforeLinkPropertiesCallbackInvalidatesOnlyTheOldFingerprint() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val network = checkNotNull(connectivity.activeNetwork)
        val capabilities = ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        val initialProperties = properties("192.0.2.53")
        shadow.setNetworkCapabilities(network, capabilities)
        shadow.setLinkProperties(network, initialProperties)

        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()
        try {
            callback.onAvailable(network)
            callback.onCapabilitiesChanged(network, capabilities)
            callback.onLinkPropertiesChanged(network, initialProperties)
            val initialSession = checkNotNull(provider.captureSession())

            // The synchronous query sees the new fingerprint before Android delivers its callback.
            val updatedProperties = properties("192.0.2.54")
            shadow.setLinkProperties(network, updatedProperties)
            val updatedSession = checkNotNull(provider.captureSession())
            callback.onLinkPropertiesChanged(network, updatedProperties)

            assertNotEquals(initialSession.snapshot.id, updatedSession.snapshot.id)
            assertFalse("A run captured before the DNS change must be invalidated", initialSession.isCurrent())
            assertTrue("The delayed callback must not invalidate a run on the new DNS", updatedSession.isCurrent())
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    private fun properties(dnsAddress: String) = LinkProperties().apply {
        interfaceName = "wlan0"
        setDnsServers(listOf(InetAddress.getByName(dnsAddress)))
    }
}
