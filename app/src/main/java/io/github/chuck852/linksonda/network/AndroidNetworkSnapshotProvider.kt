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
    private val context: Context,
    private val clock: Clock = Clock.systemUTC(),
) : NetworkSnapshotProvider {
    private data class CallbackNetwork(
        val network: Network,
        val capabilities: NetworkCapabilities? = null,
        val properties: LinkProperties? = null,
    )

    private data class DefaultNetwork(val network: Network?)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private val initialDefault = readDefaultNetwork()
    private var observedDefault = initialDefault?.network
    private var callbackNetwork = observedDefault?.let { CallbackNetwork(it) }
    private var observedFingerprint: NetworkId? = null
    private var generation = 0L
    private val mutableCurrent = MutableStateFlow<NetworkSnapshot?>(null)
    private val mutableActiveContext = MutableStateFlow(
        ActiveNetworkContext(knownOffline = initialDefault != null && observedDefault == null),
    )
    private val mutableStatusSession = MutableStateFlow<StatusNetworkSession?>(null)
    private val preferences = context.getSharedPreferences("status-network-session", Context.MODE_PRIVATE)
    private val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private var sessionIdentity: String? = preferences.getString("identity", null)
    private var statusId: String? = preferences.getString("session", null)

    override val current: StateFlow<NetworkSnapshot?> = mutableCurrent.asStateFlow()
    val activeContext: StateFlow<ActiveNetworkContext> = mutableActiveContext.asStateFlow()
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
                    clearSnapshot(knownOffline = true)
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
        if (mutableActiveContext.value.knownOffline && statusId != null) forgetStatusSession()
        try {
            connectivity?.registerDefaultNetworkCallback(callback)
        } catch (_: SecurityException) {
            // Without ACCESS_NETWORK_STATE every capture fails closed as NO_NETWORK.
        }
    }

    override suspend fun capture(): NetworkSnapshot? = captureSession()?.snapshot

    fun captureSession(): ProbeNetworkSession? = synchronized(lock) {
        val active = readDefaultNetwork()
        val network = active?.network
        if (network == null) {
            if (active != null) observeDefault(null)
            clearSnapshot(knownOffline = active != null)
            return null
        }
        val manager = connectivity ?: return null
        val snapshot = try {
            snapshot(manager.getNetworkCapabilities(network), manager.getLinkProperties(network))
                ?: mutableCurrent.value?.takeIf { observedDefault == network }
                ?: callbackNetwork?.takeIf { it.network == network }?.let {
                    snapshot(it.capabilities, it.properties)
                }
        } catch (_: SecurityException) {
            null
        }
        val confirmed = readDefaultNetwork()
        if (confirmed?.network != network) {
            if (confirmed != null) observeDefault(confirmed.network)
            clearSnapshot(knownOffline = confirmed != null && confirmed.network == null)
            return null
        }
        observeDefault(network)
        publishSnapshot(network, snapshot)
        if (snapshot == null) return null

        val startGeneration = generation
        ProbeNetworkSession(snapshot, mutableStatusSession.value?.id) {
            synchronized(lock) {
                generation == startGeneration && readDefaultNetwork()?.network == network
            }
        }
    }

    private fun readDefaultNetwork(): DefaultNetwork? = try {
        connectivity?.let { DefaultNetwork(it.activeNetwork) }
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
        mutableCurrent.value = snapshot
        mutableActiveContext.value = ActiveNetworkContext(snapshot)
    }

    private fun clearSnapshot(knownOffline: Boolean = false) {
        mutableStatusSession.value = null
        mutableCurrent.value = null
        mutableActiveContext.value = ActiveNetworkContext(knownOffline = knownOffline)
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
            // A repeated callback describes the same callback state. Republishing it could
            // undo a fresh synchronous capture that observed a newer value on this handle.
            if (next == previous) return
            callbackNetwork = next
            if (network != observedDefault) return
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
            metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            cellular = cellularDetails(context, capabilities),
        )
    }
}

internal data class StatusNetworkSession(val id: String, val networkId: NetworkId)

internal data class ActiveNetworkContext(
    val snapshot: NetworkSnapshot? = null,
    val knownOffline: Boolean = false,
)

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
