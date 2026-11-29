package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNetworkSnapshotMappingTest {
    @Test
    fun transportsAreMappedWithoutLosingOtherNetworks() {
        assertEquals(
            setOf(NetworkTransport.WIFI, NetworkTransport.VPN),
            networkTransports(wifi = true, cellular = false, ethernet = false, vpn = true),
        )
        assertEquals(
            setOf(NetworkTransport.OTHER),
            networkTransports(wifi = false, cellular = false, ethernet = false, vpn = false),
        )
    }

    @Test
    fun networkIdIsStableForTheSameNetworkAndChangesWithItsIdentity() {
        val transports = setOf(NetworkTransport.WIFI)
        val first = networkIdFor(
            interfaceName = "wlan0",
            transports = transports,
            gateways = listOf("192.168.1.1"),
            dnsServers = listOf("192.168.1.1", "1.1.1.1"),
        )
        val reordered = networkIdFor(
            interfaceName = "wlan0",
            transports = transports,
            gateways = listOf("192.168.1.1"),
            dnsServers = listOf("1.1.1.1", "192.168.1.1"),
        )
        val otherNetwork = networkIdFor(
            interfaceName = "wlan0",
            transports = transports,
            gateways = listOf("192.168.0.1"),
            dnsServers = listOf("192.168.0.1"),
        )

        assertEquals(first, reordered)
        assertTrue(first.value.startsWith("android:"))
        assertNotEquals(first, otherNetwork)
        assertNotEquals(
            first,
            networkIdFor(
                interfaceName = "eth0",
                transports = transports,
                gateways = listOf("192.168.1.1"),
                dnsServers = listOf("192.168.1.1", "1.1.1.1"),
            ),
        )
        assertNotEquals(
            first,
            networkIdFor(
                interfaceName = "wlan0",
                transports = setOf(NetworkTransport.CELLULAR),
                gateways = listOf("192.168.1.1"),
                dnsServers = listOf("192.168.1.1", "1.1.1.1"),
            ),
        )
        assertNotEquals(
            first,
            networkIdFor(
                interfaceName = "wlan0",
                transports = transports,
                gateways = listOf("192.168.1.1"),
                dnsServers = listOf("8.8.8.8"),
            ),
        )
    }

    @Test
    fun captivePortalWinsOverValidationAndInternetIsUnvalidated() {
        assertEquals(
            NetworkValidation.CAPTIVE_PORTAL,
            networkValidation(captivePortal = true, validated = true, internet = true),
        )
        assertEquals(
            NetworkValidation.VALIDATED,
            networkValidation(captivePortal = false, validated = true, internet = true),
        )
        assertEquals(
            NetworkValidation.UNVALIDATED,
            networkValidation(captivePortal = false, validated = false, internet = true),
        )
        assertEquals(
            NetworkValidation.UNKNOWN,
            networkValidation(captivePortal = false, validated = false, internet = false),
        )
    }
}
