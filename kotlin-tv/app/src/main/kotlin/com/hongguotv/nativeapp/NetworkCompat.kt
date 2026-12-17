// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.hongguotv.core.ContentHttpException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Common browse errors can be wrapped by a parser or a page-specific fallback. */
internal fun networkFailureReason(problem: Throwable): String? =
    generateSequence(problem) { it.cause }.take(8).firstNotNullOfOrNull { cause ->
        when (cause) {
            is com.hongguotv.core.SearchUnavailableException -> cause.message
            is ContentHttpException -> "HTTP ${cause.statusCode}"
            is UnknownHostException -> "无法解析服务器域名"
            is SocketTimeoutException -> "连接超时"
            is InterruptedIOException -> if (cause.message in setOf("timeout", "deadline reached")) "请求超时" else null
            is SSLException -> "安全连接失败（TLS）"
            is SocketException -> "网络连接中断"
            else -> null
        }
    }

/** Keep startup, network recovery and LAN tools usable on API 21/22 TVs. */
internal object NetworkCompat {
    fun manager(context: Context): ConnectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun register(manager: ConnectivityManager, callback: ConnectivityManager.NetworkCallback) {
        // ConnectivityManager.NetworkCallback / NetworkRequest 均为 API 21 类，
        // 4.4 上不可注册回调，调用方应走 registerLegacy 广播路径（此处兜底早退）。
        if (Build.VERSION.SDK_INT >= 21) {
            if (Build.VERSION.SDK_INT >= 24) manager.registerDefaultNetworkCallback(callback)
            else manager.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
        }
    }

    /**
     * API 19/20 fallback：ConnectivityManager.NetworkCallback 是 API 21 引入的类，
     * 4.4 上实例化即 NoClassDefFoundError，只能退 CONNECTIVITY_ACTION 广播。
     */
    fun registerLegacy(context: Context, onChange: () -> Unit): android.content.BroadcastReceiver =
        object : android.content.BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: android.content.Intent) {
                if (intent.action == ConnectivityManager.CONNECTIVITY_ACTION) onChange()
            }
        }.also { context.registerReceiver(it, android.content.IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)) }

    fun unregisterLegacy(context: Context, receiver: android.content.BroadcastReceiver?) {
        if (receiver != null) runCatching { context.unregisterReceiver(receiver) }
    }

    @Suppress("DEPRECATION")
    fun available(manager: ConnectivityManager): Boolean =
        if (Build.VERSION.SDK_INT >= 23) manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        else manager.activeNetworkInfo?.isConnected == true

    @Suppress("DEPRECATION")
    private fun active(manager: ConnectivityManager): Network? {
        if (Build.VERSION.SDK_INT >= 23) return manager.activeNetwork
        // Network / getAllNetworks 是 API 21 引入，4.4 无此概念
        if (Build.VERSION.SDK_INT >= 21) {
            val current = manager.activeNetworkInfo?.takeIf { it.isConnected } ?: return null
            return manager.allNetworks.firstOrNull { network ->
                manager.getNetworkInfo(network)?.let { it.isConnected && it.type == current.type } == true
            }
        }
        return null
    }

    /** Never offer a cellular/VPN address as a same-LAN pairing endpoint. */
    fun lanAddress(manager: ConnectivityManager): String? {
        if (Build.VERSION.SDK_INT >= 21) {
            val network = active(manager) ?: return null
            val capabilities = manager.getNetworkCapabilities(network) ?: return null
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
            return manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }
        // 4.4: NetworkCapabilities/LinkProperties 不可用，退 NetworkInterface 枚举（API 19 可用）
        return legacyLanAddress(manager)
    }

    /** API 19/20 fallback：只接受已启用的 wlan/eth 接口上的站点内网 IPv4，排除蜂窝与虚拟接口。 */
    @Suppress("DEPRECATION")
    private fun legacyLanAddress(manager: ConnectivityManager): String? {
        val info = manager.activeNetworkInfo?.takeIf { it.isConnected } ?: return null
        if (info.type == ConnectivityManager.TYPE_MOBILE) return null
        return NetworkInterface.getNetworkInterfaces()?.asSequence()
            ?.filter { it.isUp && !it.isLoopback && !it.isVirtual }
            ?.filter { it.name.startsWith("wlan") || it.name.startsWith("eth") }
            ?.flatMap { it.inetAddresses.asSequence() }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }
}
