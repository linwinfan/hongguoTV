package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 4.4 (API 19/20) TLS 兼容层。
 *
 * 实测配方来源：2026-12-09 Android 4.4.2 模拟器 × 红果真实接口端到端验证。4.4 存在四个叠加问题：
 *  1. 裸 SSLSocket 默认只启用 SSLv3+TLSv1（TLS 1.2 在 supported 里但默认关闭），红果服务器拒绝
 *     TLS < 1.2 → 必须强制启用 TLS 1.2；
 *  2. 系统 CA 库（2013 快照）没有 DigiCert Global Root G2（红果证书链根，2013-08 发布）→
 *     必须随包捆绑，且与系统根合并成复合 TrustManager，避免其他域名（如 GitHub 更新检查）校验失败；
 *  3. SSLContext.getInstance("TLS") 默认 provider 选到旧 JSSE（只到 TLSv1）→ 必须显式 AndroidOpenSSL；
 *  4. 双栈网络下对不可路由 IPv6 会傻等 connect 超时，不自动回退 → IPv4 优先解析。
 *
 * SNI 由 OkHttp 3.12 在 API < 21 上反射 setHostname() 自动处理，无需本层干预。
 * API 21+ 系统默认已满足 1-3，本层直通，不影响现有行为。
 */
object NetTls {
    private const val TAG = "NetTls"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cached: Pair<SSLSocketFactory, X509TrustManager>? = null

    /** 仅 4.4/4.3- 需要适配；21+ 直通。 */
    val needed: Boolean
        get() = Build.VERSION.SDK_INT < 21

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 给 OkHttpClient.Builder 套上 4.4 TLS 兼容配置；21+ 或尚未 init（如 Robolectric 单测）直通。 */
    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        if (!needed || appContext == null) return builder
        return try {
            val (factory, trustManager) = tls12WithG2()
            builder
                .sslSocketFactory(Tls12EnforcingFactory(factory), trustManager)
                .dns(IPv4FirstDns)
        } catch (e: Exception) {
            Log.w(TAG, "TLS compat setup failed, fallback to platform default", e)
            builder
        }
    }

    private fun tls12WithG2(): Pair<SSLSocketFactory, X509TrustManager> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val context = appContext ?: error("NetTls.init(context) must be called first")
            // 系统默认锚点（GitHub 等其他域名继续可用）
            val systemTm = defaultTrustManager()
            // 捆绑的 DigiCert Global Root G2（红果链锚点）
            val g2Tm = g2TrustManager(context)
            val composite = CompositeTrustManager(listOf(systemTm, g2Tm))
            val provider = try {
                SSLContext.getInstance("TLS", "AndroidOpenSSL")
            } catch (e: Exception) {
                SSLContext.getInstance("TLS")
            }
            provider.init(null, arrayOf<TrustManager>(composite), null)
            return Pair(provider.socketFactory, composite).also { cached = it }
        }
    }

    private fun defaultTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }

    private fun g2TrustManager(context: Context): X509TrustManager {
        val certificate = context.resources.openRawResource(R.raw.digicert_g2).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificate(input)
        }
        // 内存 BKS：4.4 的旧 BouncyCastle 无法加载新版 keytool 生成的 PKCS12（PBKDF2-HmacSHA256 MAC），
        // 直接解析 DER 再注入 KeyStore 可完全绕开文件格式兼容问题。
        val keyStore = KeyStore.getInstance("BKS")
        keyStore.load(null, null)
        keyStore.setCertificateEntry("digicert_global_root_g2", certificate)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(keyStore)
        return tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }

    /** 任一委托 TrustManager 通过即信任：系统根覆盖常规域名，捆绑 G2 覆盖红果链。 */
    private class CompositeTrustManager(
        private val delegates: List<X509TrustManager>,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            var last: Exception? = null
            for (delegate in delegates) {
                try {
                    delegate.checkClientTrusted(chain, authType)
                    return
                } catch (e: Exception) {
                    last = e
                }
            }
            throw last ?: SecurityException("no trust manager available")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            var last: Exception? = null
            for (delegate in delegates) {
                try {
                    delegate.checkServerTrusted(chain, authType)
                    return
                } catch (e: Exception) {
                    last = e
                }
            }
            throw last ?: SecurityException("no trust manager available")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            delegates.flatMap { it.acceptedIssuers.asList() }.toTypedArray()
    }

    /** 每个新建 SSLSocket 强制启用 TLS 1.2（4.4 默认 enabled 只有 SSLv3+TLSv1）。 */
    private class Tls12EnforcingFactory(
        private val delegate: SSLSocketFactory,
    ) : SSLSocketFactory() {
        private fun enforce(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val enabled = socket.enabledProtocols.toMutableList()
                if (!enabled.contains("TLSv1.2") && socket.supportedProtocols.contains("TLSv1.2")) {
                    enabled.add("TLSv1.2")
                }
                socket.enabledProtocols = enabled.toTypedArray()
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = enforce(delegate.createSocket())
        override fun createSocket(host: String, port: Int): Socket = enforce(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            enforce(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(address: InetAddress, port: Int): Socket = enforce(delegate.createSocket(address, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            enforce(delegate.createSocket(address, port, localAddress, localPort))
        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            enforce(delegate.createSocket(socket, host, port, autoClose))
    }

    /** IPv4 优先解析：4.4 对不可路由 IPv6 会等满 connect 超时且不自动回退。 */
    private object IPv4FirstDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            val v4 = addresses.filter { it is Inet4Address }
            if (v4.isEmpty()) return addresses
            val v6 = addresses.filter { it !is Inet4Address }
            return v4 + v6
        }
    }
}
