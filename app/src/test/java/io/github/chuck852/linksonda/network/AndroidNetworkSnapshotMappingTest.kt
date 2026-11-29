package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import org.junit.Assert.assertEquals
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
