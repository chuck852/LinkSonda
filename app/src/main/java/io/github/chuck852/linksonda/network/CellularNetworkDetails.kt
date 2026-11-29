package io.github.chuck852.linksonda.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import io.github.chuck852.linksonda.domain.CellularNetworkDetails
import io.github.chuck852.linksonda.domain.CellularTechnology

/** Read telephony facts only when Android associates the observed bearer with one subscription. */
internal fun cellularDetails(context: Context, capabilities: NetworkCapabilities): CellularNetworkDetails? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    ) return null
    val subscription = (capabilities.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
        ?.takeIf { SubscriptionManager.isValidSubscriptionId(it) && it != SubscriptionManager.DEFAULT_SUBSCRIPTION_ID }
        ?: return null
    val hasRadio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS)
    } else {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    }
    if (!hasRadio) return null
    val telephony = context.getSystemService(TelephonyManager::class.java)
        ?.createForSubscriptionId(subscription) ?: return null
    val operator = readTelephony { telephony.networkOperatorName }?.trim()?.takeIf(String::isNotEmpty)
    val technology = readRadioTechnology(context, telephony)
    return CellularNetworkDetails(operator, technology).takeIf { operator != null || technology != null }
}

@SuppressLint("MissingPermission") // Checked explicitly using the API 33 normal permission.
private fun readRadioTechnology(context: Context, telephony: TelephonyManager): CellularTechnology? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.READ_BASIC_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
    ) return null
    return readTelephony { cellularTechnology(telephony.dataNetworkType) }
}

private inline fun <T> readTelephony(read: () -> T): T? = try {
    read()
} catch (_: SecurityException) {
    null
} catch (_: UnsupportedOperationException) {
    null
}

@Suppress("DEPRECATION") // Older Android devices can still report these legacy radio types.
internal fun cellularTechnology(networkType: Int): CellularTechnology? = when (networkType) {
    TelephonyManager.NETWORK_TYPE_GSM -> CellularTechnology.GSM
    TelephonyManager.NETWORK_TYPE_GPRS -> CellularTechnology.GPRS
    TelephonyManager.NETWORK_TYPE_EDGE -> CellularTechnology.EDGE
    TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_TD_SCDMA -> CellularTechnology.UMTS
    TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
    TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> CellularTechnology.HSPA
    TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT -> CellularTechnology.CDMA
    TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
    TelephonyManager.NETWORK_TYPE_EVDO_B, TelephonyManager.NETWORK_TYPE_EHRPD -> CellularTechnology.EVDO
    TelephonyManager.NETWORK_TYPE_LTE -> CellularTechnology.LTE
    TelephonyManager.NETWORK_TYPE_NR -> CellularTechnology.NR
    TelephonyManager.NETWORK_TYPE_IDEN -> CellularTechnology.OTHER
    else -> null
}
