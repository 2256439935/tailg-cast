package com.tailg.cast

import android.app.Application

class TailgApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PrivKitBridge.init(this)
        // 先把无障碍状态灌进 StateFlow，避免首页首帧误报“未开启”
        NavAccessibility.isEnabled(this)
    }
}
