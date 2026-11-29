package io.github.chuck852.linksonda.network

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
