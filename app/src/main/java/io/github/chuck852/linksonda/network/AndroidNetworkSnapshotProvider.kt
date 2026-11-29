package io.github.chuck852.linksonda.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import java.net.Inet4Address
import java.net.Inet6Address
import java.time.Clock
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-scoped Android snapshot source. A snapshot describes the active default network, not a
 * probe result, and is refreshed on connectivity callbacks and immediately before every capture.
 * The network id is local-only and lets Room keep results from different networks apart.
 */
internal class AndroidNetworkSnapshotProvider(
    context: Context,
    private val clock: Clock = Clock.systemUTC(),
) : NetworkSnapshotProvider {
    private data class CachedNetwork(val handle: Long, val snapshot: NetworkSnapshot)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val cachedNetwork = AtomicReference<CachedNetwork?>(null)
    private val mutableCurrent = MutableStateFlow(readSnapshot())

    override val current: StateFlow<NetworkSnapshot?> = mutableCurrent.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh()
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onUnavailable() {
            refresh()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            refresh()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            refresh()
        }
    }

    init {
        try {
            connectivity?.registerDefaultNetworkCallback(callback)
        } catch (_: SecurityException) {
            // Without ACCESS_NETWORK_STATE every capture fails closed as NO_NETWORK.
        }
    }

    override suspend fun capture(): NetworkSnapshot? = refresh()

    private fun refresh(): NetworkSnapshot? {
        val snapshot = readSnapshot()
        mutableCurrent.value = snapshot
        return snapshot
    }

    private fun readSnapshot(): NetworkSnapshot? {
        val manager = connectivity ?: return null
        val network = try {
            manager.activeNetwork
        } catch (_: SecurityException) {
            return null
        }
        if (network == null) {
            cachedNetwork.set(null)
            return null
        }
        val capabilities = try {
            manager.getNetworkCapabilities(network)
        } catch (_: SecurityException) {
            null
        }
        val linkProperties = try {
            manager.getLinkProperties(network)
        } catch (_: SecurityException) {
            null
        }
        if (capabilities == null || linkProperties == null) {
            // During handover Android can briefly report the network without its properties.
            // Reuse a recent snapshot for the same network instead of inventing a new id that
            // would hide just-saved history.
            val cached = cachedNetwork.get()
            val age = cached?.let {
                java.time.Duration.between(it.snapshot.capturedAt, clock.instant()).seconds
            }
            return cached
                ?.takeIf { it.handle == network.networkHandle && age != null && age in 0..10 }
                ?.snapshot
        }
        val transports = capabilities.toTransports()
        val snapshot = NetworkSnapshot(
            id = networkIdFor(
                interfaceName = linkProperties?.interfaceName,
                transports = transports,
                gateways = linkProperties?.routes
                    ?.mapNotNull { route -> route.gateway?.hostAddress }
                    .orEmpty(),
                dnsServers = linkProperties?.dnsServers
                    ?.mapNotNull { address -> address.hostAddress }
                    .orEmpty(),
            ),
            capturedAt = clock.instant(),
            transports = transports,
            ipFamilies = linkProperties.toIpFamilies(),
            validation = capabilities.toValidation(),
        )
        cachedNetwork.set(CachedNetwork(network.networkHandle, snapshot))
        return snapshot
    }
}

private fun NetworkCapabilities.toTransports(): Set<NetworkTransport> = networkTransports(
    wifi = hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    cellular = hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    ethernet = hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
    vpn = hasTransport(NetworkCapabilities.TRANSPORT_VPN),
)

private fun NetworkCapabilities.toValidation(): NetworkValidation = networkValidation(
    captivePortal = hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
    validated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    internet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
)

private fun LinkProperties?.toIpFamilies(): Set<IpFamily> = buildSet {
    this@toIpFamilies?.linkAddresses?.forEach { linkAddress ->
        when (linkAddress.address) {
            is Inet4Address -> add(IpFamily.IPV4)
            is Inet6Address -> add(IpFamily.IPV6)
        }
    }
}
