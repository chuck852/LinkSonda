package io.github.chuck852.linksonda.ui.overview

import io.github.chuck852.linksonda.domain.CellularNetworkDetails
import io.github.chuck852.linksonda.domain.CellularTechnology
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkUiSummaryTest {
    @Test
    fun unknownAndKnownOfflineHaveDistinctPresenceAndNeitherClaimsVpnInactive() {
        val unknown = networkUiSummary(null)
        val offline = networkUiSummary(null, knownOffline = true)

        assertFalse(unknown.contextKnown)
        assertFalse(unknown.knownOffline)
        assertNull(unknown.vpn)
        assertTrue(offline.contextKnown)
        assertTrue(offline.knownOffline)
        assertNull(offline.vpn)
    }

    @Test
    fun knownNetworkKeepsReportedFactsAndLeavesUnavailableParametersUnknown() {
        val observed = NetworkSnapshot(
            id = NetworkId("observed"),
            capturedAt = Instant.EPOCH,
            transports = setOf(NetworkTransport.CELLULAR, NetworkTransport.VPN),
            ipFamilies = setOf(IpFamily.IPV4, IpFamily.IPV6),
            validation = NetworkValidation.UNVALIDATED,
            metered = true,
            cellular = CellularNetworkDetails(technology = CellularTechnology.LTE),
        )
        val summary = networkUiSummary(observed)

        assertTrue(summary.contextKnown)
        assertFalse(summary.knownOffline)
        assertEquals(observed.transports, summary.transports)
        assertEquals(true, summary.vpn)
        assertEquals(observed.ipFamilies, summary.ipFamilies)
        assertEquals(NetworkValidation.UNVALIDATED, summary.validation)
        assertEquals(true, summary.metered)
        assertNull(summary.cellular?.operator)
        assertEquals(CellularTechnology.LTE, summary.cellular?.technology)

        val wifi = networkUiSummary(
            observed.copy(
                transports = setOf(NetworkTransport.WIFI),
                ipFamilies = emptySet(),
                metered = null,
                cellular = null,
            ),
        )
        assertEquals(false, wifi.vpn)
        assertTrue(wifi.ipFamilies.isEmpty())
        assertNull(wifi.metered)
        assertNull(wifi.cellular)
    }
}
