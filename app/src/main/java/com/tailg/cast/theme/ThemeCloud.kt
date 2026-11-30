package com.tailg.cast.theme

import android.content.Context
import com.tailg.probe.Config
import com.tailg.probe.LogSink
import com.tailg.probe.ProbeService
import com.tailg.probe.RootShell
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 官方主题云端状态上报（best-effort）。
 *
 * 官方 App 在安装成功/失败后会调用：
 *   POST api/theme/notifyUpgradeStatus
 *   token, version, themeversion, task, status_code(501=失败 502=成功)
 *
 * 我们直传不走官方 createUpgradeTask，云端可能没有对应 task；
 * 因此这里只做“尽力上报”，失败只写日志，不影响车机安装。
 */
object ThemeCloud {

    private const val HOST = "https://api.support.thinkerride.com/"
    private const val FALLBACK = "https://iov.edaoduo.com/prod/gw/api/"
    private const val OFFICIAL_PREFS =
        "/data/data/com.tailg.run.intelligence/shared_prefs/com.tailg.run.intelligence.xml"

    @Volatile
    private var cachedToken = ""
    @Volatile
    private var cachedAt = 0L

    fun reportInstallResult(
        ctx: Context,
        task: String,
        themeVersion: String,
        success: Boolean,
    ) {
        if (task.isBlank() || themeVersion.isBlank()) return
        val code = if (success) 502 else 501
        Thread({
            val token = thinkRideToken(ctx)
            if (token.isBlank()) {
                LogSink.line("THEME_CLOUD", "跳过上报：没有 ThinkRide token")
                return@Thread
            }
            val version = carVersion()
            if (version.isBlank()) {
                LogSink.line("THEME_CLOUD", "跳过上报：还没有拿到车机 UC 版本")
                return@Thread
            }
            val body = form(
                "token" to token,
                "version" to version,
                "themeversion" to themeVersion,
                "task" to task,
                "status_code" to code.toString(),
            )
            val paths = listOf(
                HOST + "api/theme/notifyUpgradeStatus",
                FALLBACK + "api/theme/notifyUpgradeStatus",
            )
            var last = ""
            for (url in paths) {
                val r = post(url, body, token)
                last = r.second
                LogSink.line(
                    "THEME_CLOUD",
                    "notifyUpgradeStatus $code task=$task themeversion=$themeVersion -> " +
                        "${if (r.first) "OK" else "FAIL"} ${clip(last)}",
                )
                if (r.first) return@Thread
            }
            LogSink.line("THEME_CLOUD", "上报失败（云端可能没有这个 task）：${clip(last)}")
        }, "theme-cloud-status").apply { isDaemon = true }.start()
    }

    /**
     * 主题接口要的是官方 App 的 ThinkRide JWT（3 段），不是本 App config 里的
     * Tailg v1 token。优先从官方 App 的 shared_prefs 读 key_token_cached；
     * 读不到再退回 config（通常会报 Wrong number of segments）。
     */
    private fun thinkRideToken(ctx: Context): String {
        val now = System.currentTimeMillis()
        if (cachedToken.isNotBlank() && now - cachedAt < 10 * 60_000L) return cachedToken

        val local = Config.load(ctx).cloudToken
        if (isJwt(local)) {
            cachedToken = local
            cachedAt = now
            return local
        }

        val r = RootShell.runRedacted("cat $OFFICIAL_PREFS", "read-official-theme-token")
        if (r.ok) {
            val m = Regex("""<string name="key_token_cached">([^<]+)</string>""").find(r.out)
            val t = m?.groupValues?.get(1)?.trim().orEmpty()
            if (isJwt(t)) {
                cachedToken = t
                cachedAt = now
                LogSink.line("THEME_CLOUD", "使用官方 App 的 ThinkRide token")
                return t
            }
        }
        LogSink.line("THEME_CLOUD", "没有读到官方 App 的 ThinkRide token，尝试本地 token")
        return local
    }

    private fun isJwt(s: String): Boolean =
        s.startsWith("eyJ") && s.count { it == '.' } == 2

    /** 从 ProbeService 收到的 17818 版本块里取 UC=... 字符串。 */
    private fun carVersion(): String {
        val raw = ProbeService.carVersionText
        if (raw.isBlank()) return ""
        val m = Regex("""UC=[^ |]+""").find(raw) ?: return ""
        return m.value
    }

    private fun form(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }

    private fun post(url: String, body: String, token: String): Pair<Boolean, String> {
        var c: HttpURLConnection? = null
        return try {
            c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 12000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("User-Agent", "okhttp/4.2.2")
            c.setRequestProperty("language", "zh_CN")
            c.setRequestProperty("authorization", token)
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val input: InputStream? = if (code >= 400) c.errorStream else c.inputStream
            val buf = ByteArrayOutputStream()
            input?.use { i ->
                val b = ByteArray(8192)
                while (true) {
                    val n = i.read(b)
                    if (n <= 0) break
                    buf.write(b, 0, n)
                }
            }
            val text = buf.toString("UTF-8")
            (code in 200..299) to text
        } catch (t: Throwable) {
            false to (t.message ?: t.toString())
        } finally {
            try {
                c?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clip(s: String, n: Int = 300): String =
        if (s.length <= n) s else s.take(n) + "…"
}
