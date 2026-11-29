package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.NetworkId
import io.github.chuck852.linksonda.domain.NetworkTransport
import io.github.chuck852.linksonda.domain.NetworkValidation

internal fun networkTransports(
    wifi: Boolean,
    cellular: Boolean,
    ethernet: Boolean,
    vpn: Boolean,
): Set<NetworkTransport> = buildSet {
    if (wifi) add(NetworkTransport.WIFI)
    if (cellular) add(NetworkTransport.CELLULAR)
    if (ethernet) add(NetworkTransport.ETHERNET)
    if (vpn) add(NetworkTransport.VPN)
    if (isEmpty()) add(NetworkTransport.OTHER)
}

internal fun networkValidation(
    captivePortal: Boolean,
    validated: Boolean,
    internet: Boolean,
): NetworkValidation = when {
    captivePortal -> NetworkValidation.CAPTIVE_PORTAL
    validated -> NetworkValidation.VALIDATED
    internet -> NetworkValidation.UNVALIDATED
    else -> NetworkValidation.UNKNOWN
}

/**
 * Stable local identity for the same network across process restarts. Android network handles are
 * only valid inside one process, so the id is derived from the interface, transports, gateways and
 * DNS servers. Only the digest is persisted; no SSID, address or DNS name is stored.
 */
internal fun networkIdFor(
    interfaceName: String?,
    transports: Set<NetworkTransport>,
    gateways: List<String>,
    dnsServers: List<String>,
): NetworkId {
    val material = buildString {
        append(interfaceName.orEmpty())
        append('|')
        append(transports.map(NetworkTransport::name).sorted().joinToString(","))
        append('|')
        append(gateways.map(String::lowercase).sorted().joinToString(","))
        append('|')
        append(dnsServers.map(String::lowercase).sorted().joinToString(","))
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    return NetworkId("android:$digest")
}
