package com.hongguotv.core

import okhttp3.OkHttpClient

/**
 * HTTP 传输定制钩子。core 是纯 JVM 模块，无法感知 Android 版本差异；
 * app 层在启动时注册实现（如 Android 4.4 的 TLS 1.2 + 捆绑根证书适配），
 * 未注册时保持平台默认行为。
 */
object HttpHook {
    @Volatile
    var configure: ((OkHttpClient.Builder) -> OkHttpClient.Builder)? = null

    fun apply(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        configure?.invoke(builder) ?: builder
}
