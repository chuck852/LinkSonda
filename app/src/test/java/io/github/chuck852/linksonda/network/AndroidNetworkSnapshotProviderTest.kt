package io.github.chuck852.linksonda.network

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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

    @Test
    fun sameBootAndHandleRestoreTheStatusIdAcrossProviderRecreation() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val network = checkNotNull(connectivity.activeNetwork)
        shadow.setNetworkCapabilities(network, wifiCapabilities())
        shadow.setLinkProperties(network, properties("192.0.2.53"))
        assertTrue(Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7))

        val first = captureStatus(context, connectivity)
        assertEquals(first, captureStatus(context, connectivity))

        assertTrue(Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8))
        val afterReboot = captureStatus(context, connectivity)
        assertEquals(first.networkId, afterReboot.networkId)
        assertNotEquals(first.id, afterReboot.id)
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric selects the simulated default handle through NetworkInfo.
    fun observedHandoffRotatesTheStatusIdEvenWithEqualFingerprints() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val wifi = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        val mobile = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
        shadow.setActiveNetworkInfo(wifi)
        val original = checkNotNull(connectivity.activeNetwork)
        val capabilities = wifiCapabilities()
        val link = properties("192.0.2.53")
        shadow.setNetworkCapabilities(original, capabilities)
        shadow.setLinkProperties(original, link)
        assertTrue(Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7))

        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()
        try {
            callback.onAvailable(original)
            callback.onCapabilitiesChanged(original, capabilities)
            callback.onLinkPropertiesChanged(original, link)
            val first = checkNotNull(provider.captureSession())
            val firstStatus = checkNotNull(provider.statusSession.value)

            shadow.setActiveNetworkInfo(mobile)
            val replacement = checkNotNull(connectivity.activeNetwork)
            assertNotEquals(original.networkHandle, replacement.networkHandle)
            callback.onAvailable(replacement)
            assertNull(provider.statusSession.value)
            // Keep the reported link and transport facts equal while the platform handle changes.
            callback.onCapabilitiesChanged(replacement, capabilities)
            callback.onLinkPropertiesChanged(replacement, link)
            val handedOff = checkNotNull(provider.statusSession.value)
            assertEquals(firstStatus.networkId, handedOff.networkId)
            assertNotEquals(firstStatus.id, handedOff.id)
            assertFalse(first.isCurrent())

            shadow.setActiveNetworkInfo(wifi)
            val returned = checkNotNull(connectivity.activeNetwork)
            assertEquals(original.networkHandle, returned.networkHandle)
            callback.onAvailable(returned)
            callback.onCapabilitiesChanged(returned, capabilities)
            callback.onLinkPropertiesChanged(returned, link)
            val returnedStatus = checkNotNull(provider.statusSession.value)
            assertEquals(firstStatus.networkId, returnedStatus.networkId)
            assertNotEquals(firstStatus.id, returnedStatus.id)
            assertNotEquals(handedOff.id, returnedStatus.id)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    @Test
    fun onAvailableForTheSynchronouslyCapturedNetworkKeepsLiveStatus() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val network = checkNotNull(connectivity.activeNetwork)
        val capabilities = wifiCapabilities()
        val link = properties("192.0.2.53")
        shadow.setNetworkCapabilities(network, capabilities)
        shadow.setLinkProperties(network, link)

        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()
        try {
            val captured = checkNotNull(provider.captureSession())
            val status = checkNotNull(provider.statusSession.value)
            callback.onAvailable(network)
            assertEquals(captured.snapshot.id, provider.current.value?.id)
            assertEquals(status, provider.statusSession.value)
            assertTrue(captured.isCurrent())
            callback.onCapabilitiesChanged(network, capabilities)
            callback.onLinkPropertiesChanged(network, link)
            assertEquals(status, provider.statusSession.value)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    private fun captureStatus(context: Application, connectivity: ConnectivityManager): StatusNetworkSession {
        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        try {
            val captured = checkNotNull(provider.captureSession())
            return checkNotNull(provider.statusSession.value).also {
                assertEquals(captured.statusId, it.id)
                assertEquals(captured.snapshot.id, it.networkId)
            }
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    private fun wifiCapabilities(): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun properties(dnsAddress: String) = LinkProperties().apply {
        interfaceName = "wlan0"
        setDnsServers(listOf(InetAddress.getByName(dnsAddress)))
    }
}
