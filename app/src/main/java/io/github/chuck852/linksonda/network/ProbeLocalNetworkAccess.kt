package io.github.chuck852.linksonda.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.os.Build
import java.net.InetAddress

internal class ProbeLocalNetworkAccess(
    private val isBlocked: (String, InetAddress?, Int?) -> Boolean = { _, _, _ -> false },
) {
    fun blocks(host: String, address: InetAddress? = null, dnsPort: Int? = null): Boolean =
        isBlocked(host, address, dnsPort)

    companion object {
        fun android(context: Context): ProbeLocalNetworkAccess {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            return ProbeLocalNetworkAccess { host, address, dnsPort ->
                if (Build.VERSION.SDK_INT < 37 || manager == null ||
                    context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    return@ProbeLocalNetworkAccess false
                }
                val network = manager.activeNetwork ?: return@ProbeLocalNetworkAccess false
                val capabilities = manager.getNetworkCapabilities(network)
                    ?: return@ProbeLocalNetworkAccess false
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                ) {
                    return@ProbeLocalNetworkAccess false
                }
                if (host.trimEnd('.').endsWith(".local", ignoreCase = true)) {
                    return@ProbeLocalNetworkAccess true
                }
                val destination = address ?: try {
                    InetAddresses.parseNumericAddress(host.removeSurrounding("[", "]"))
                } catch (_: IllegalArgumentException) {
                    return@ProbeLocalNetworkAccess false
                }
                if (destination.isLoopbackAddress) return@ProbeLocalNetworkAccess false

                val properties = manager.getLinkProperties(network)
                if (dnsPort == 53 && destination in properties?.dnsServers.orEmpty()) {
                    return@ProbeLocalNetworkAccess false
                }
                destination.isLinkLocalAddress || destination.isMulticastAddress ||
                    destination.hostAddress == "255.255.255.255" ||
                    properties?.routes.orEmpty().any { route ->
                        !route.hasGateway() && route.destination.prefixLength > 0 &&
                            route.matches(destination)
                    }
            }
        }
    }
}
