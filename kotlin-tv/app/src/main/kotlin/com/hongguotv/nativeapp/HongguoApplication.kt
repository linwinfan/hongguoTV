package com.hongguotv.nativeapp

import androidx.multidex.MultiDexApplication
import com.hongguotv.core.HttpHook

/**
 * 启动序：multidex（minSdk 19 必需，由基类完成）→ TLS 兼容层初始化 → 注册 core HTTP 钩子。
 * NetTls 在 API 21+ 直通，不影响现有设备行为；4.4/4.3- 上强制 TLS 1.2 + 捆绑 G2 根 + IPv4 优先。
 */
class HongguoApplication : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        NetTls.init(this)
        HttpHook.configure = { builder -> NetTls.configure(builder) }
    }
}
