package com.tailg.cast

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import com.tailg.probe.LogSink
import com.tailg.probe.RootShell
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 无障碍服务的状态检查和开启入口。 */
object NavAccessibility {

    data class EnableResult(
        val ok: Boolean,
        val via: String = "",
        val detail: String = "",
    )

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val autoEnableRunning = AtomicBoolean(false)

    @Volatile
    private var autoEnableToastShown = false

    /**
     * App 启动时调用：无障碍没开就在后台尝试自动开启。
     * Root / Shizuku / priv-kit 可能还没就绪，所以等一会儿并重试几次；
     * 全部失败只提示一次，不强制跳系统设置。
     */
    fun autoEnableOnStart(ctx: Context) {
        if (!autoEnableRunning.compareAndSet(false, true)) return
        Thread({
            try {
                // 刚安装/系统同步无障碍列表时状态会短暂不准，先等 1 秒再判定。
                Thread.sleep(1_000)
                if (isEnabled(ctx)) return@Thread
                var last: EnableResult? = null
                repeat(6) { attempt ->
                    if (isEnabled(ctx)) return@Thread
                    if (attempt > 0) Thread.sleep(3_000)
                    last = enableViaPrivileged(ctx)
                    LogSink.line(
                        "NAV",
                        "启动自动开启无障碍 ${attempt + 1}/6: ok=${last.ok} via=${last.via} ${last.detail}",
                    )
                    if (last.ok) return@Thread
                }
                if (!autoEnableToastShown) {
                    autoEnableToastShown = true
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(
                            ctx,
                            "无障碍未开启，自动开启失败；请授予 Root/Shizuku 或到系统设置手动开启",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            } catch (t: Throwable) {
                LogSink.line("NAV", "启动自动开启无障碍异常: $t")
            } finally {
                autoEnableRunning.set(false)
            }
        }, "a11y-auto-enable").apply { isDaemon = true }.start()
    }

    fun enableViaPrivileged(ctx: Context): EnableResult {
        if (isEnabled(ctx)) return EnableResult(true, "已开启")
        val comp = "${ctx.packageName}/${NavAccessibilityService::class.java.name}"
        val short = "${ctx.packageName}/.${NavAccessibilityService::class.java.simpleName}"
        val cur = try {
            Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val existing = cur.split(':')
            .map { it.trim() }
            .filter {
                it.isNotEmpty() &&
                    !it.equals("null", true) &&
                    !it.equals(comp, true) &&
                    !it.equals(short, true)
            }
        val next = (existing + comp).joinToString(":")
        val cmd = "settings put secure enabled_accessibility_services '$next' && " +
            "settings put secure accessibility_enabled 1"

        // 0) 已授予 WRITE_SECURE_SETTINGS（adb pm grant 或系统签名）时直接写，最快且不需要 Root/Shizuku
        if (enableViaSettings(ctx, next)) return EnableResult(true, "直接写入")

        var lastDetail = ""
        if (PrivKitBridge.isConnected()) {
            val r = RootShell.runRedacted(cmd, "enable-accessibility")
            if (r.ok && isEnabled(ctx)) return EnableResult(true, "priv-kit")
            lastDetail = r.out.orEmpty()
        }
        if (ShizukuBridge.isGranted()) {
            val r = ShizukuBridge.run(cmd, "enable-accessibility")
            if (r.ok && isEnabled(ctx)) return EnableResult(true, "Shizuku")
            lastDetail = r.out.orEmpty()
        }
        val rootRes = RootShell.runRedacted(cmd, "enable-accessibility")
        if (rootRes.ok && isEnabled(ctx)) return EnableResult(true, "Root")
        if (rootRes.out.isNotBlank()) lastDetail = rootRes.out
        return EnableResult(false, "", lastDetail)
    }

    private fun enableViaSettings(ctx: Context, next: String): Boolean {
        return try {
            val resolver = ctx.contentResolver
            Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                next,
            )
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            isEnabled(ctx)
        } catch (t: Throwable) {
            LogSink.line("NAV", "直接写入无障碍设置失败: $t")
            false
        }
    }

    fun isEnabled(ctx: Context): Boolean {
        val result = try {
            val enabled = Settings.Secure.getInt(
                ctx.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            ) == 1
            if (!enabled) {
                false
            } else {
                val services = Settings.Secure.getString(
                    ctx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ).orEmpty()
                val short = "${ctx.packageName}/.${NavAccessibilityService::class.java.simpleName}"
                val full = "${ctx.packageName}/${NavAccessibilityService::class.java.name}"
                services.split(':').any { it.equals(short, true) || it.equals(full, true) }
            }
        } catch (_: Throwable) {
            false
        }
        if (_enabled.value != result) _enabled.value = result
        return result
    }

    fun openSettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Throwable) {
        }
    }
}
