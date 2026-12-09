// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

internal data class LanInputAddress(val address: String, val label: String)

internal object LanInputAddresses {
    fun privateV4(addresses: List<InetAddress>): List<String> =
        addresses
            .filter {
                it is Inet4Address &&
                    it.isSiteLocalAddress &&
                    !it.isLoopbackAddress &&
                    !it.isLinkLocalAddress
            }
            .mapNotNull { it.hostAddress }
            .distinct()

    fun find(connectivity: ConnectivityManager): List<LanInputAddress> {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            val active =
                if (android.os.Build.VERSION.SDK_INT >= 23) connectivity.activeNetwork else null
            val rows =
                connectivity.allNetworks
                    .sortedBy { if (it == active) 0 else 1 }
                    .flatMap { network ->
                        val caps =
                            connectivity.getNetworkCapabilities(network)
                                ?: return@flatMap emptyList()
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                            return@flatMap emptyList()
                        val label =
                            when {
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "网线网络"
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                                else -> return@flatMap emptyList()
                            }
                        privateV4(
                                connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().map {
                                    it.address
                                }
                            )
                            .map { LanInputAddress(it, label) }
                    }
            if (rows.isNotEmpty()) return rows.distinctBy { it.address }
            // Some TV firmwares omit the underlying network when a VPN is the default.
            return fromNetworkInterfaces { it.name }
        }
        // 4.4: Network/NetworkCapabilities/LinkProperties 均为 API 21 类，<21 不可触碰。
        // 降级：activeNetworkInfo（deprecated，19 可用）判定网络类型，地址走网卡枚举。
        return findLegacy(connectivity)
    }

    @Suppress("DEPRECATION")
    private fun findLegacy(connectivity: ConnectivityManager): List<LanInputAddress> {
        val info = connectivity.activeNetworkInfo
        return fromNetworkInterfaces { legacyLabel(it.name, info) }
    }

    @Suppress("DEPRECATION")
    private fun legacyLabel(ifaceName: String, info: NetworkInfo?): String {
        val isWireless = Regex("^(wlan|wifi|wlp)[0-9a-z_.-]*$").matches(ifaceName)
        val connected = info != null && info.isConnected
        return when {
            connected && info!!.type == ConnectivityManager.TYPE_WIFI && isWireless -> "Wi-Fi"
            connected && info!!.type == ConnectivityManager.TYPE_ETHERNET && !isWireless -> "网线网络"
            else -> ifaceName
        }
    }

    private fun fromNetworkInterfaces(labelOf: (NetworkInterface) -> String): List<LanInputAddress> =
        NetworkInterface.getNetworkInterfaces()
            ?.toList()
            .orEmpty()
            .filter { iface ->
                iface.isUp &&
                    !iface.isLoopback &&
                    Regex("^(wlan|wifi|wlp|eth|en)[0-9a-z_.-]*$").matches(iface.name)
            }
            .flatMap { iface ->
                privateV4(iface.inetAddresses.toList()).map { LanInputAddress(it, labelOf(iface)) }
            }
            .distinctBy { it.address }
}
