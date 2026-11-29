package io.github.chuck852.linksonda.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.core.content.edit
import io.github.chuck852.linksonda.domain.IpFamily
import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkSnapshot
import io.github.chuck852.linksonda.domain.NetworkSnapshotProvider
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation
import java.net.Inet4Address
import java.net.Inet6Address
import java.time.Clock
import java.util.UUID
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
    private val mutableStatusSession = MutableStateFlow<StatusNetworkSession?>(null)
    private val preferences = context.getSharedPreferences("status-network-session", Context.MODE_PRIVATE)
    private val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private var sessionIdentity: String? = preferences.getString("identity", null)
    private var statusId: String? = preferences.getString("session", null)

    override val current: StateFlow<NetworkSnapshot?> = mutableCurrent.asStateFlow()
    val statusSession: StateFlow<StatusNetworkSession?> = mutableStatusSession.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (callbackNetwork?.network == network) return
                if (observedDefault != network) {
                    observeDefault(network)
                    clearSnapshot()
                }
                callbackNetwork = CallbackNetwork(network)
            }
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (callbackNetwork?.network != network) return
                callbackNetwork = null
                if (observedDefault == network) {
                    observeDefault(null)
                    clearSnapshot()
                }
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
        if (observedDefault == null && statusId != null) forgetStatusSession()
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
            observeDefault(null)
            clearSnapshot()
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
        observeDefault(network)
        publishSnapshot(network, snapshot)
        if (snapshot == null) return null

        val startGeneration = generation
        ProbeNetworkSession(snapshot, mutableStatusSession.value?.id) {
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
            forgetStatusSession()
        }
    }

    // Both synchronous captures and callbacks can be first to observe a new fingerprint.
    // An incomplete snapshot can clear the UI without erasing the last known session identity.
    private fun publishSnapshot(network: Network, snapshot: NetworkSnapshot?) {
        if (network != observedDefault) return
        if (snapshot != null) {
            val previous = observedFingerprint
            if (previous != null && previous != snapshot.id) {
                generation++
                forgetStatusSession()
            }
            observedFingerprint = snapshot.id
        }
        mutableCurrent.value = snapshot
        mutableStatusSession.value = snapshot?.let {
            val identity = "$bootCount:${network.networkHandle}:${it.id.value}"
            if (statusId == null || sessionIdentity != identity) {
                statusId = UUID.randomUUID().toString()
                sessionIdentity = identity
                // Persist once at the session boundary before a scoped result can be committed.
                if (bootCount >= 0) preferences.edit(commit = true) {
                    putString("identity", identity)
                    putString("session", statusId)
                }
            }
            StatusNetworkSession(requireNotNull(statusId), it.id)
        }
    }

    private fun clearSnapshot() {
        mutableCurrent.value = null
        mutableStatusSession.value = null
    }

    private fun forgetStatusSession() {
        sessionIdentity = null
        statusId = null
        mutableStatusSession.value = null
        if (bootCount >= 0) preferences.edit(commit = true) {
            remove("identity")
            remove("session")
        }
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

internal data class StatusNetworkSession(val id: String, val networkId: NetworkId)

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
