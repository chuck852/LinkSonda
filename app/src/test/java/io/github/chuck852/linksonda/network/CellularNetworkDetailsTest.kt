package io.github.chuck852.linksonda.network

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import io.github.chuck852.linksonda.domain.CellularNetworkDetails
import io.github.chuck852.linksonda.domain.CellularTechnology
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class CellularNetworkDetailsTest {
    @Test
    fun usesOnlyActualPacketRadioTypes() {
        val mapped = listOf(
            TelephonyManager.NETWORK_TYPE_LTE to CellularTechnology.LTE,
            TelephonyManager.NETWORK_TYPE_NR to CellularTechnology.NR,
            TelephonyManager.NETWORK_TYPE_HSPAP to CellularTechnology.HSPA,
            TelephonyManager.NETWORK_TYPE_EDGE to CellularTechnology.EDGE,
            TelephonyManager.NETWORK_TYPE_UNKNOWN to null,
            TelephonyManager.NETWORK_TYPE_IWLAN to null,
            Int.MAX_VALUE to null,
        )
        for ((radioType, technology) in mapped) {
            assertEquals("data radio type $radioType", technology, cellularTechnology(radioType))
        }
    }

    @Test
    fun readsOperatorAndRadioFromTheSubscriptionAssociatedWithTheBearer() {
        val application = applicationWithKnownSubscription()
        shadowOf(application).grantPermissions(Manifest.permission.READ_BASIC_PHONE_STATE)

        assertEquals(
            CellularNetworkDetails("Test network", CellularTechnology.LTE),
            cellularDetails(application, cellularCapabilities(identified = true)),
        )
    }

    @Test
    fun unassociatedCellularAndVpnContextsDoNotBorrowKnownTelephonyFacts() {
        val application = applicationWithKnownSubscription()
        shadowOf(application).grantPermissions(Manifest.permission.READ_BASIC_PHONE_STATE)
        val vpnCapabilities = cellularCapabilities(identified = true).also {
            shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

        assertNull(cellularDetails(application, cellularCapabilities(identified = false)))
        assertNull(cellularDetails(application, vpnCapabilities))
    }

    @Test
    fun missingBasicPhoneStatePermissionLeavesRadioTechnologyUnknown() {
        val application = applicationWithKnownSubscription()
        shadowOf(application).denyPermissions(Manifest.permission.READ_BASIC_PHONE_STATE)

        assertEquals(
            CellularNetworkDetails(operator = "Test network"),
            cellularDetails(application, cellularCapabilities(identified = true)),
        )
    }

    private fun applicationWithKnownSubscription(): Application {
        val application = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS, true)
        val unscoped = checkNotNull(application.getSystemService(TelephonyManager::class.java))
        val associated = ReflectionHelpers.callConstructor(TelephonyManager::class.java)
        shadowOf(unscoped).apply {
            setNetworkOperatorName("Other SIM")
            setDataNetworkType(TelephonyManager.NETWORK_TYPE_NR)
            setTelephonyManagerForSubscriptionId(SUBSCRIPTION_ID, associated)
        }
        shadowOf(associated).apply {
            setNetworkOperatorName(" Test network ")
            setDataNetworkType(TelephonyManager.NETWORK_TYPE_LTE)
            setReadPhoneStatePermission(true)
        }
        return application
    }

    private fun cellularCapabilities(identified: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).apply {
                addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (identified) {
                    setNetworkSpecifier(TelephonyNetworkSpecifier.Builder().setSubscriptionId(SUBSCRIPTION_ID).build())
                }
            }
        }

    private companion object {
        const val SUBSCRIPTION_ID = 11
    }
}
