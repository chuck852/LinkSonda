package io.github.chuck852.linksonda.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import java.net.Inet4Address
import java.net.Inet6Address
import java.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App-scoped Android snapshot source. A snapshot describes the active default network, not a
 * probe result. Callback properties are ordered by Android and belong to the supplied Network.
 * The live default-network session is tracked separately from the persisted history key.
 */
internal class AndroidNetworkSnapshotProvider(
    context: Context,
    private val clock: Clock = Clock.systemUTC(),
) : NetworkSnapshotProvider {
    private data class CallbackNetwork(
        val network: Network,
        val capabilities: NetworkCapabilities? = null,
        val properties: LinkProperties? = null,
    )

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var callbackNetwork: CallbackNetwork? = null
    private var observedDefault = activeNetwork()
    private var observedFingerprint: NetworkId? = null
    private var generation = 0L
    private val mutableCurrent = MutableStateFlow<NetworkSnapshot?>(null)

    override val current: StateFlow<NetworkSnapshot?> = mutableCurrent.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (callbackNetwork?.network == network) return
                observeDefault(network)
                callbackNetwork = CallbackNetwork(network)
                mutableCurrent.value = null
            }
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (callbackNetwork?.network != network) return
                observeDefault(null)
                callbackNetwork = null
                mutableCurrent.value = null
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            updateCallbackNetwork(network) { it.copy(capabilities = networkCapabilities) }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            updateCallbackNetwork(network) { it.copy(properties = linkProperties) }
        }
    }

    init {
        try {
            connectivity?.registerDefaultNetworkCallback(callback)
        } catch (_: SecurityException) {
            // Without ACCESS_NETWORK_STATE every capture fails closed as NO_NETWORK.
        }
    }

    override suspend fun capture(): NetworkSnapshot? = captureSession()?.snapshot

    fun captureSession(): ProbeNetworkSession? = synchronized(lock) {
        val network = activeNetwork()
        if (network == null) {
            mutableCurrent.value = null
            return null
        }
        val manager = connectivity ?: return null
        val snapshot = try {
            snapshot(manager.getNetworkCapabilities(network), manager.getLinkProperties(network))
                ?: callbackNetwork?.takeIf { it.network == network }?.let {
                    snapshot(it.capabilities, it.properties)
                }
        } catch (_: SecurityException) {
            null
        }
        if (activeNetwork() != network) return null
        publishSnapshot(network, snapshot)
        if (snapshot == null) return null

        val startGeneration = generation
        ProbeNetworkSession(snapshot) {
            synchronized(lock) {
                generation == startGeneration && activeNetwork() == network
            }
        }
    }

    private fun activeNetwork(): Network? = try {
        connectivity?.activeNetwork
    } catch (_: SecurityException) {
        null
    }

    private fun observeDefault(network: Network?) {
        if (observedDefault != network) {
            generation++
            observedDefault = network
            observedFingerprint = null
        }
    }

    // Both synchronous captures and callbacks can be first to observe a new fingerprint.
    // An incomplete snapshot can clear the UI without erasing the last known session identity.
    private fun publishSnapshot(network: Network, snapshot: NetworkSnapshot?) {
        if (network == observedDefault && snapshot != null) {
            val previous = observedFingerprint
            if (previous != null && previous != snapshot.id) generation++
            observedFingerprint = snapshot.id
        }
        mutableCurrent.value = snapshot
    }

    private fun updateCallbackNetwork(network: Network, update: (CallbackNetwork) -> CallbackNetwork) {
        synchronized(lock) {
            val previous = callbackNetwork?.takeIf { it.network == network } ?: return
            val next = update(previous)
            callbackNetwork = next
            val snapshot = snapshot(next.capabilities, next.properties) ?: return
            publishSnapshot(network, snapshot)
        }
    }

    private fun snapshot(
        capabilities: NetworkCapabilities?,
        properties: LinkProperties?,
    ): NetworkSnapshot? {
        if (capabilities == null || properties == null) return null
        val transports = capabilities.toTransports()
        return NetworkSnapshot(
            id = networkIdFor(
                interfaceName = properties.interfaceName,
                transports = transports,
                gateways = properties.routes.mapNotNull { it.gateway?.hostAddress },
                dnsServers = properties.dnsServers.mapNotNull { it.hostAddress },
            ),
            capturedAt = clock.instant(),
            transports = transports,
            ipFamilies = properties.toIpFamilies(),
            validation = capabilities.toValidation(),
        )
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

private fun LinkProperties.toIpFamilies(): Set<IpFamily> = buildSet {
    linkAddresses.forEach { linkAddress ->
        when (linkAddress.address) {
            is Inet4Address -> add(IpFamily.IPV4)
            is Inet6Address -> add(IpFamily.IPV6)
        }
    }
}
