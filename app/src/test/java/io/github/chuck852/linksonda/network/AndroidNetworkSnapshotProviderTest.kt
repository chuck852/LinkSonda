package io.github.chuck852.linksonda.network

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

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
            val updatedStatus = provider.statusSession.value
            // A queued payload of the old fingerprint must not roll back the synchronous capture.
            callback.onLinkPropertiesChanged(network, initialProperties)
            assertEquals(updatedStatus, provider.statusSession.value)
            assertEquals(updatedSession.snapshot, provider.activeContext.value.snapshot)
            callback.onLinkPropertiesChanged(network, updatedProperties)

            assertNotEquals(initialSession.snapshot.id, updatedSession.snapshot.id)
            assertFalse("A run captured before the DNS change must be invalidated", initialSession.isCurrent())
            assertTrue("The delayed callback must not invalidate a run on the new DNS", updatedSession.isCurrent())
            assertEquals(updatedStatus, provider.statusSession.value)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric selects the simulated default handle through NetworkInfo.
    fun callbackTimelineSeparatesWifiMobileVpnAndOfflineAndDropsOldPayloads() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val wifiInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        val mobileInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
        shadow.setActiveNetworkInfo(wifiInfo)
        val wifi = checkNotNull(connectivity.activeNetwork)
        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()

        try {
            val wifiCaps = wifiCapabilities().also {
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            val wifiLink = properties("192.0.2.53").apply {
                setLinkAddresses(listOf(linkAddress("192.0.2.1/24"), linkAddress("2001:db8::1/64")))
            }
            callback.onAvailable(wifi)
            callback.onCapabilitiesChanged(wifi, wifiCaps)
            assertEquals(ActiveNetworkContext(), provider.activeContext.value)
            callback.onLinkPropertiesChanged(wifi, wifiLink)
            val wifiStatus = checkNotNull(provider.statusSession.value)
            assertEquals(setOf(NetworkTransport.WIFI), provider.current.value?.transports)
            assertEquals(setOf(IpFamily.IPV4, IpFamily.IPV6), provider.current.value?.ipFamilies)
            assertEquals(false, provider.current.value?.metered)
            assertEquals(NetworkValidation.VALIDATED, provider.current.value?.validation)

            shadow.setActiveNetworkInfo(mobileInfo)
            val mobile = checkNotNull(connectivity.activeNetwork)
            val mobileCaps = capabilities(NetworkCapabilities.TRANSPORT_CELLULAR)
            val mobileLink = properties("192.0.2.54").apply { interfaceName = "rmnet0" }
            publish(callback, mobile, mobileCaps, mobileLink)
            val mobileStatus = checkNotNull(provider.statusSession.value)
            assertEquals(setOf(NetworkTransport.CELLULAR), provider.current.value?.transports)
            assertEquals(true, provider.current.value?.metered)
            assertNotEquals(wifiStatus.id, mobileStatus.id)

            callback.onCapabilitiesChanged(wifi, wifiCaps)
            callback.onLinkPropertiesChanged(wifi, wifiLink)
            callback.onLost(wifi)
            assertEquals(mobileStatus, provider.statusSession.value)

            val vpn = ShadowNetwork.newInstance(71)
            val vpnCaps = capabilities(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR)
            publish(callback, vpn, vpnCaps, properties("192.0.2.55").apply { interfaceName = "tun0" })
            assertEquals(setOf(NetworkTransport.VPN, NetworkTransport.CELLULAR), provider.current.value?.transports)
            assertNull(provider.current.value?.cellular)
            assertNotEquals(mobileStatus.id, provider.statusSession.value?.id)

            publish(callback, mobile, mobileCaps, mobileLink)
            assertEquals(mobileStatus.networkId, provider.statusSession.value?.networkId)
            assertNotEquals(mobileStatus.id, provider.statusSession.value?.id)

            shadow.setActiveNetworkInfo(null)
            callback.onLost(mobile)
            assertEquals(ActiveNetworkContext(knownOffline = true), provider.activeContext.value)
            assertNull(provider.statusSession.value)
            assertNull(provider.captureSession())

            shadow.setActiveNetworkInfo(wifiInfo)
            publish(callback, checkNotNull(connectivity.activeNetwork), wifiCaps, wifiLink)
            assertEquals(false, provider.activeContext.value.knownOffline)
            assertEquals(wifiStatus.networkId, provider.statusSession.value?.networkId)
            assertNotEquals(wifiStatus.id, provider.statusSession.value?.id)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric selects the simulated default handle through NetworkInfo.
    fun processRecreationWithDifferentHandleStartsANewStatusSession() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val wifiInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        val mobileInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
        assertTrue(Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7))
        val identicalCapabilities = wifiCapabilities()
        val identicalLink = properties("192.0.2.53")

        shadow.setActiveNetworkInfo(wifiInfo)
        val original = checkNotNull(connectivity.activeNetwork)
        shadow.setNetworkCapabilities(original, identicalCapabilities)
        shadow.setLinkProperties(original, identicalLink)
        val first = captureStatus(context, connectivity)

        shadow.setActiveNetworkInfo(mobileInfo)
        val replacement = checkNotNull(connectivity.activeNetwork)
        assertNotEquals(original, replacement)
        shadow.setNetworkCapabilities(replacement, identicalCapabilities)
        shadow.setLinkProperties(replacement, identicalLink)
        val restarted = captureStatus(context, connectivity)
        assertEquals(first.networkId, restarted.networkId)
        assertNotEquals(first.id, restarted.id)
    }

    @Test
    fun noDefaultAtStartupAndAtCaptureIsKnownOffline() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        shadow.setActiveNetworkInfo(null)
        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()
        try {
            assertEquals(ActiveNetworkContext(knownOffline = true), provider.activeContext.value)
            assertNull(provider.captureSession())
            assertEquals(ActiveNetworkContext(knownOffline = true), provider.activeContext.value)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    @Test
    fun unavailableConnectivityServiceDoesNotImplyOffline() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val context = object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
        }
        val provider = AndroidNetworkSnapshotProvider(context)

        assertEquals(ActiveNetworkContext(), provider.activeContext.value)
        assertNull(provider.captureSession())
        assertEquals(ActiveNetworkContext(), provider.activeContext.value)
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric selects the simulated default handle through NetworkInfo.
    fun lateInitialCallbacksDoNotUndoSynchronouslyObservedHandoff() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(connectivity)
        val wifiInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI))
        val mobileInfo = checkNotNull(connectivity.getNetworkInfo(ConnectivityManager.TYPE_MOBILE))
        shadow.setActiveNetworkInfo(wifiInfo)
        val wifi = checkNotNull(connectivity.activeNetwork)
        val provider = AndroidNetworkSnapshotProvider(context)
        val callback = shadow.networkCallbacks.single()
        try {
            shadow.setActiveNetworkInfo(mobileInfo)
            val mobile = checkNotNull(connectivity.activeNetwork)
            val mobileCaps = capabilities(NetworkCapabilities.TRANSPORT_CELLULAR)
            val mobileLink = properties("192.0.2.54").apply { interfaceName = "rmnet0" }
            shadow.setNetworkCapabilities(mobile, mobileCaps)
            shadow.setLinkProperties(mobile, mobileLink)
            val captured = checkNotNull(provider.captureSession())
            val status = checkNotNull(provider.statusSession.value)

            publish(callback, wifi, wifiCapabilities(), properties("192.0.2.53"))
            callback.onLost(wifi)
            assertEquals(status, provider.statusSession.value)
            assertEquals(captured.snapshot, provider.activeContext.value.snapshot)

            publish(callback, mobile, mobileCaps, mobileLink)
            assertEquals(status, provider.statusSession.value)
            assertTrue(captured.isCurrent())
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

    private fun wifiCapabilities(): NetworkCapabilities = capabilities(NetworkCapabilities.TRANSPORT_WIFI)

    private fun capabilities(vararg transports: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { capabilities ->
            for (transport in transports) shadowOf(capabilities).addTransportType(transport)
        }

    private fun publish(
        callback: ConnectivityManager.NetworkCallback,
        network: Network,
        capabilities: NetworkCapabilities,
        link: LinkProperties,
    ) {
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onLinkPropertiesChanged(network, link)
    }

    private fun linkAddress(value: String): LinkAddress =
        ReflectionHelpers.callConstructor(LinkAddress::class.java, ClassParameter.from(String::class.java, value))

    private fun properties(dnsAddress: String) = LinkProperties().apply {
        interfaceName = "wlan0"
        setDnsServers(listOf(InetAddress.getByName(dnsAddress)))
    }
}
