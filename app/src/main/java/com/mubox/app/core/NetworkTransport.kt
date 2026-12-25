package com.mubox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.mubox.app.utils.DefaultNetworkListener

/**
 * Transport-type label for fault-localization log lines
 * (`network=wifi|cellular|ethernet|vpn|unknown`): which physical
 * network a resolution / probe actually ran on, so a 解析失败 batch
 * can be tied to WiFi vs cellular without asking the user. Transport
 * type only — no SSID, no IP address, no carrier name, no GPS, and
 * [ConnectivityManager.getNetworkCapabilities] needs no location
 * permission.
 *
 * Physical transports win over VPN: a VPN running over WiFi reports
 * both, and the physical leg is the one that localizes the fault.
 * `vpn` therefore means no physical transport was identified.
 */
internal fun networkTransportLabel(
    wifi: Boolean,
    cellular: Boolean,
    ethernet: Boolean,
    vpn: Boolean
): String = when {
    ethernet -> "ethernet"
    wifi -> "wifi"
    cellular -> "cellular"
    vpn -> "vpn"
    else -> "unknown"
}

/**
 * Label for [network] when the caller already selected the physical
 * network it dialed on; otherwise selects the best physical network
 * the same way latency tests do, falling back to the active network
 * (which may honestly report `vpn`) and finally `unknown`.
 */
internal fun physicalNetworkTransportLabel(context: Context, network: Network? = null): String {
    val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "unknown"
    val target = network
        ?: DefaultNetworkListener.selectBestPhysicalNetwork(connectivityManager)
        ?: connectivityManager.activeNetwork
    val capabilities = target?.let { connectivityManager.getNetworkCapabilities(it) }
        ?: return "unknown"
    return networkTransportLabel(
        wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
        vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    )
}
