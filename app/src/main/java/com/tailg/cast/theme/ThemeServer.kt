package com.tailg.cast.theme

import android.content.Context
import android.content.Intent
import android.util.Log
import com.tailg.probe.Config
import com.tailg.probe.LogSink
import com.tailg.probe.ProbeService
import com.tailg.probe.RootShell
import com.tailg.probe.WifiLink
import com.tailg.protocol.Codec
import com.tailg.protocol.RawFrame
import com.tailg.protocol.ThemeFileProtocol
import com.tailg.protocol.ThemePackageInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 官方协议区分两类资源：
 * - THEME：仪表主题（ThemeEventManager）
 * - WALLPAPER：仪表壁纸（WallpaperEventManager）
 */
enum class ThemeUploadMode(val func: String, val label: String) {
    THEME("THEME", "仪表主题"),
    WALLPAPER("WALLPAPER", "仪表壁纸"),
}

enum class ThemeServerAction {
    UPLOAD,
    CLEANUP,
    OVERWRITE_THEME_STAGING,
    OVERWRITE_WALLPAPER_STAGING,
    CLEAN_NAVI_CACHE,
}

/**
 * 主题/壁纸上传服务：17818 控制 + 19000 文件（$FILE）。
 *
 * 按官方 ThinkRide（ThemeEventManager / WallpaperEventManager + OtaWriter + OtaReader）状态机实现：
 * 1) 17818: act=1 查询空间与残留任务 -> act=2 下发 task -> act=4 type=0 车辆条件检查
 * 2) 19000: 逐个文件发送 $FILE(0x01) 文件头 -> 等 item=12 crc=0 -> 发分片 $FILE(0x02) -> $FILE(0x03)
 *           -> 处理 item=13 loss 补包 -> 等 act=3 result=2 (切换下一文件) / result=0 (全部收齐)
 *           文件名必须是 <ThemeID>_<ver>_theme_<md5前10>_config.ini / _package.zip
 * 3) 17818: act=4 type=0 复查车辆状态 -> act=4 type=1 触发校验安装
 *           -> 轮询 act=1 等待 upresult=0 -> act=6 完成清理
 */
class ThemeServer(
    private val ctx: Context,
    private val pkg: ThemePackageInfo?,
    private val mode: ThemeUploadMode,
    private val listener: Listener,
    private val action: ThemeServerAction = ThemeServerAction.UPLOAD,
) {

    interface Listener {
        fun onState(text: String)
        fun onProgress(label: String, sent: Long, total: Long)
        fun onLog(line: String)
        fun onError(message: String)
        fun onDone()

        /** 已把安装请求交给车机，车机随后会重启，结果无法在当前连接里确认。 */
        fun onInstalledPending(message: String) {}
    }

    private data class IncomingJson(val port: Int, val json: JSONObject)

    private enum class FileResult { NEXT_FILE, DONE_ALL }

    private enum class InstallState { SUCCESS, FAILED, SUBMITTED }

    private val config: Config = Config.load(ctx)
    private val totalBytes: Long = if (pkg != null) pkg.configFile.length() + pkg.packageFile.length() else 0L
    private val sent = AtomicLong(0)

    @Volatile
    private var running = true

    /** act=4 type=1 已返回 result=0，车机开始安装；此后的断连是重启，不是失败。 */
    @Volatile
    private var installSubmitted = false

    @Volatile
    private var cloudReported = false

    @Volatile
    private var controlSocket: Socket? = null

    @Volatile
    private var fileSocket: Socket? = null

    @Volatile
    private var controlOut: OutputStream? = null

    @Volatile
    private var fileOut: OutputStream? = null

    private val controlOutLock = Any()
    private val fileOutLock = Any()

    private var controlServer: ServerSocket? = null
    private var fileServer: ServerSocket? = null

    private val controlConnected = CountDownLatch(1)
    private val fileConnected = CountDownLatch(1)
    private val tucReady = CountDownLatch(1)
    private val events = LinkedBlockingQueue<IncomingJson>()
    private var watchdog: Thread? = null
    private var heartbeatThread: Thread? = null

    fun start() {
        Thread({ run() }, "theme-upload").start()
        watchdog = Thread({
            try {
                Thread.sleep(240_000)
                if (running) {
                    fail("等待车机超时（4 分钟）：确认车机已连上手机热点")
                }
            } catch (ignored: InterruptedException) {
            }
        }, "theme-watchdog").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        controlConnected.countDown()
        fileConnected.countDown()
        closeQuietly(controlSocket)
        closeQuietly(fileSocket)
        closeQuietly(controlServer)
        closeQuietly(fileServer)
        watchdog?.interrupt()
        heartbeatThread?.interrupt()
        LogSink.close()
    }

    private fun run() {
        try {
            LogSink.open(ctx.getExternalFilesDir(null) ?: ctx.filesDir)
            if (!WifiLink.connected && !config.carSsid.isNullOrBlank()) {
                logBoth("车机临时 Wi-Fi 未连接，自动请求连接 ${config.carSsid}")
                WifiLink.connect(ctx.applicationContext, config.carSsid, config.carPass)
            }
            bind()
            val targetPkg = pkg
            when (action) {
                ThemeServerAction.CLEANUP -> {
                    logBoth("监听 0.0.0.0:17818 · 空间诊断与残留清理")
                    listener.onState("等待车机连接 17818（空间诊断与残留清理）")
                }
                ThemeServerAction.OVERWRITE_THEME_STAGING -> {
                    logBoth("监听 0.0.0.0:17818 / 19000 · THEME 暂存区覆盖清理")
                    listener.onState("等待车机连接 17818 / 19000（覆盖清理 THEME 暂存区）")
                }
                ThemeServerAction.OVERWRITE_WALLPAPER_STAGING -> {
                    logBoth("监听 0.0.0.0:17818 / 19000 · WALLPAPER 暂存区覆盖清理")
                    listener.onState("等待车机连接 17818 / 19000（覆盖清理 WALLPAPER 暂存区）")
                }
                ThemeServerAction.CLEAN_NAVI_CACHE -> {
                    logBoth("监听 0.0.0.0:17818 · 清理车机导航缓存")
                    listener.onState("等待车机连接 17818（清理车机导航缓存）")
                }
                ThemeServerAction.UPLOAD -> {
                    logBoth("监听 0.0.0.0:17818 / 19000 · 协议 func=${mode.func}")
                    listener.onState("等待车机连接 17818 / 19000（${mode.label}）")
                }
            }

            Thread({ acceptControl() }, "theme-control").apply { isDaemon = true; start() }
            Thread({ acceptFiles() }, "theme-files").apply { isDaemon = true; start() }

            if (!controlConnected.await(120, TimeUnit.SECONDS)) {
                fail("等待车机连接 17818 超时")
                return
            }
            if (!running) return
            // 等车机完成 TUC GET 握手再发指令，避免刚建连时被车机忽略
            tucReady.await(2000, TimeUnit.MILLISECONDS)
            if (running) Thread.sleep(200)
            if (!running) return

            when (action) {
                ThemeServerAction.CLEANUP -> {
                    runDiagnosticAndCleanup()
                    return
                }
                ThemeServerAction.CLEAN_NAVI_CACHE -> {
                    runCleanNaviCache()
                    return
                }
                ThemeServerAction.OVERWRITE_THEME_STAGING,
                ThemeServerAction.OVERWRITE_WALLPAPER_STAGING,
                -> {
                    if (!fileConnected.await(60, TimeUnit.SECONDS)) {
                        fail("等待车机连接 19000 超时")
                        return
                    }
                    if (!running) return
                    val func = if (action == ThemeServerAction.OVERWRITE_WALLPAPER_STAGING) "WALLPAPER" else "THEME"
                    runOverwriteStaging(func)
                    return
                }
                ThemeServerAction.UPLOAD -> {
                    if (!fileConnected.await(60, TimeUnit.SECONDS)) {
                        fail("等待车机连接 19000 超时")
                        return
                    }
                    if (!running) return
                    runStateMachine(targetPkg!!)
                }
            }
        } catch (t: Throwable) {
            if (running) {
                if (installSubmitted && isConnectionLoss(t)) {
                    logBoth("车机连接已断开（正在重启安装）：${t.message}")
                    listener.onInstalledPending("安装已提交，仪表重启后请查看主题")
                } else {
                    fail("上传失败：${t.message}")
                }
            }
        }
    }

    private fun isConnectionLoss(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return t is java.io.IOException ||
            "broken pipe" in m ||
            "connection reset" in m ||
            "socket closed" in m ||
            "connection abort" in m
    }

    private fun bind() {
        var last: Throwable? = null
        repeat(2) { attempt ->
            try {
                controlServer = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", 17818))
                }
                fileServer = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", 19000))
                }
                return
            } catch (t: Throwable) {
                last = t
                closeQuietly(controlServer)
                closeQuietly(fileServer)
                controlServer = null
                fileServer = null
                if (attempt == 0) {
                    listener.onLog("端口被占，先停掉本 App 投屏或原厂 App 后重试")
                    try {
                        ctx.stopService(Intent(ctx, ProbeService::class.java))
                    } catch (ignored: Throwable) {
                    }
                    RootShell.run("am force-stop com.tailg.run.intelligence")
                    Thread.sleep(1000)
                }
            }
        }
        throw last ?: IllegalStateException("端口绑定失败")
    }

    private fun acceptControl() {
        try {
            val s = controlServer?.accept() ?: return
            controlSocket = s
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = 1000
            val out = s.getOutputStream()
            controlOut = out
            listener.onLog("车机已连接 17818")
            // 对齐官方 DeviceWrapper.java:54-57：17818 建连后主动发 TUC GET + 版本请求 + 设备类型
            sendInitialHandshake(out)
            startHeartbeat(out)
            controlConnected.countDown()
            readLoop(17818, PushbackInputStream(s.getInputStream(), 8), out, controlOutLock)
        } catch (t: Throwable) {
            if (running) fail("17818 连接异常：${t.message}")
        }
    }

    private fun sendInitialHandshake(out: OutputStream) {
        try {
            sendJson(17818, out, controlOutLock, """{"msg_id":27,"func":"TUC","act":"GET"}""")
            synchronized(controlOutLock) {
                out.write(Codec.frame(1, 1, ByteArray(0)))
                out.write(Codec.frame(1, 0x17, byteArrayOf(0, 0, 0, 2)))
                out.flush()
            }
        } catch (_: Throwable) {
        }
    }

    /** 对齐官方 m5.java (DeviceWriter.java:44)：每 2000ms 主动发一次 02 01 心跳保活。 */
    private fun startHeartbeat(out: OutputStream) {
        heartbeatThread?.interrupt()
        heartbeatThread = Thread({
            val hb = Codec.frame(2, 1, ByteArray(0))
            while (running && !installSubmitted) {
                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running || installSubmitted) break
                try {
                    synchronized(controlOutLock) {
                        out.write(hb)
                        out.flush()
                    }
                } catch (_: Throwable) {
                    break
                }
            }
        }, "theme-17818-hb").apply { isDaemon = true; start() }
    }

    private fun acceptFiles() {
        try {
            val s = fileServer?.accept() ?: return
            fileSocket = s
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = 1000
            fileOut = s.getOutputStream()
            listener.onLog("车机已连接 19000")
            fileConnected.countDown()
            readLoop(19000, PushbackInputStream(s.getInputStream(), 8), fileOut!!, fileOutLock)
        } catch (t: Throwable) {
            if (running) fail("19000 连接异常：${t.message}")
        }
    }

    private fun readLoop(
        port: Int,
        input: PushbackInputStream,
        output: OutputStream,
        outLock: Any,
    ) {
        while (running) {
            val first = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (t: Throwable) {
                if (running) listener.onLog("$port 读断开：${t.message}")
                return
            }
            if (first < 0) {
                if (running) listener.onLog("$port 对端关闭连接")
                return
            }
            input.unread(first)

            // 兼容极少数固件在 19000 直接发裸 JSON 的情况；正常情况都是 EE FD 帧或二进制帧
            if (first == '{'.code) {
                val raw = readBraceJson(input) ?: continue
                logBoth("$port<< $raw")
                parseAndEnqueue(port, raw, output, outLock)
                continue
            }

            val frame: RawFrame = try {
                Codec.readFrame(input) ?: return
            } catch (_: SocketTimeoutException) {
                continue
            } catch (t: Throwable) {
                if (running) logBoth("$port 读帧失败：${t.message}")
                return
            }

            LogSink.rawFrame("THEME_$port", "RX", frame.type, frame.cmd, frame.payload)
            if (Codec.isJson(frame)) {
                val text = Codec.jsonText(frame)
                logBoth("$port<< ${text.take(300)}")
                parseAndEnqueue(port, text, output, outLock)
            } else {
                handleBinary(port, frame, output, outLock)
            }
        }
    }

    private fun parseAndEnqueue(port: Int, text: String, output: OutputStream, outLock: Any) {
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return
        }
        if (json.optString("func") == "TUC" && json.optString("act") == "GET") {
            sendJson(
                port,
                output,
                outLock,
                """{"msg_id":27,"func":"TUC","act":"SEND","tuc":"${config.tuc}","tucs":${config.tucs}}""",
            )
            sendJson(port, output, outLock, """{"msg_id":27,"func":"TUC","act":"STATUS","status":1}""")
            tucReady.countDown()
            return
        }
        if (json.optString("func") == "TUC" && json.optString("act") == "SEND") {
            tucReady.countDown()
            return
        }
        events.offer(IncomingJson(port, json))
    }

    private fun readBraceJson(input: PushbackInputStream): String? {
        val bos = ByteArrayOutputStream()
        var depth = 0
        val deadline = System.currentTimeMillis() + 3000
        while (running && System.currentTimeMillis() < deadline) {
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (b < 0) return null
            bos.write(b)
            if (b == '{'.code) depth++
            if (b == '}'.code) {
                depth--
                if (depth <= 0) return bos.toString("UTF-8")
            }
            if (bos.size() > 16384) return bos.toString("UTF-8")
        }
        return null
    }

    private fun handleBinary(port: Int, frame: RawFrame, output: OutputStream, outLock: Any) {
        if (frame.type == 1 && frame.cmd == 1) {
            val blocks = ByteArray(4 * 128)
            copyBlock(config.version, blocks, 0)
            copyBlock(config.mcuVersion, blocks, 128)
            copyBlock(config.ucVersion, blocks, 256)
            copyBlock(config.tucVersion, blocks, 384)
            synchronized(outLock) {
                output.write(Codec.frame(1, 2, blocks))
                output.flush()
            }
            listener.onLog("$port>> 版本块")
        } else if (frame.type == 1 && frame.cmd == 0x11) {
            synchronized(outLock) {
                output.write(Codec.frame(1, 0x12, Codec.fixedString(config.mac, 32)))
                output.flush()
            }
            listener.onLog("$port>> MAC")
        } else if (frame.type == 2 && frame.cmd == 1) {
            // 必须回心跳 02 01，否则车机约 8 秒收不到心跳回包就会主动断掉 17818，
            // 导致 28~30MB 大包刚传完（约 7s）就在 act=4 处超时无回包。
            try {
                synchronized(outLock) {
                    output.write(Codec.frame(2, 1, ByteArray(0)))
                    output.flush()
                }
            } catch (_: Throwable) {
            }
        } else {
            listener.onLog("$port<< 二进制 ${frame.head()}")
        }
    }

    private fun runDiagnosticAndCleanup() {
        listener.onState("正在查询车机存储空间与残留任务…")

        fun fmtMb(bytes: Long): String = if (bytes < 0) "$bytes" else "%.2f MB (%d B)".format(bytes / 1024.0 / 1024.0, bytes)

        fun queryAct1(func: String, extra: String = ""): JSONObject? {
            sendControlJson("""{"msg_id":27,"func":"$func","act":1$extra}""")
            val resp = awaitJson(5_000) {
                it.json.optString("func") == func && it.json.optInt("act") == 1
            }?.json
            if (resp == null) {
                logBoth("$func act=1 无响应")
                return null
            }
            val disk = resp.optLong("diskspace", -999)
            val theme = resp.optLong("themespace", -999)
            val spst = resp.optInt("spst", -1)
            val task = resp.optString("task", "")
            val file = resp.optString("file", "")
            val fileSize = resp.optLong("filesize", 0)
            val upres = resp.optInt("upresult", -1)
            logBoth(
                "$func act=1: diskspace=${fmtMb(disk)}, themespace=${fmtMb(theme)}, spst=$spst, task=$task, file=$file ($fileSize B), upresult=$upres | raw=$resp",
            )
            return resp
        }

        fun sendAct(func: String, act: Int) {
            sendControlJson("""{"msg_id":27,"func":"$func","act":$act}""")
            val resp = awaitJson(2_500) {
                it.json.optString("func") == func && it.json.optInt("act") == act
            }?.json
            logBoth("$func act=$act 清理回包：${resp?.toString() ?: "无回包"}")
            Thread.sleep(150)
        }

        val before = queryAct1("THEME")
        val beforeDisk = before?.optLong("diskspace", -1) ?: -1L
        sendAct("THEME", 5)
        sendAct("THEME", 6)

        // OTA 暂存区检查与清理（官方 ab.a(0) / ab.P() / ab.V()）
        queryAct1("OTA", ""","type":0""")
        sendAct("OTA", 5)
        sendAct("OTA", 6)

        // 清除车机骑行记录（官方 ab.d()）
        sendControlJson("""{"msg_id":27,"func":"RIDE","act":"clean"}""")
        val rideResp = awaitJson(2_000) {
            it.json.optString("func") == "RIDE"
        }?.json
        logBoth("RIDE clean 回包：${rideResp?.toString() ?: "无回包"}")

        // 告知车机 COREDUMP 错误日志已上报成功，触发清理（官方 ab.e(0) / OtaRequest.java:943）
        sendControlJson("""{"msg_id":27,"func":"COREDUMP","act":"REQUEST","result":0}""")
        val coredumpResp = awaitJson(2_000) {
            it.json.optString("func") == "COREDUMP"
        }?.json
        logBoth("COREDUMP REQUEST(result=0) 回包：${coredumpResp?.toString() ?: "无回包"}")

        // 官方 ab.i() / ab.h() 使用 msg_id=28 查询 userdata / ota_tmp
        for (diskFunc in listOf("UPDATE", "8773EWP_UPDATE")) {
            sendControlJson("""{"msg_id":28,"func":"$diskFunc","act":"GET_DISKSPACE"}""")
            val diskResp = awaitJson(2_000) {
                it.json.optString("func") == diskFunc && it.json.optString("act") == "GET_DISKSPACE"
            }?.json
            logBoth("$diskFunc(msg_id=28) GET_DISKSPACE: ${diskResp?.toString() ?: "无回包"}")
        }

        sendControlJson("""{"msg_id":27,"func":"INSIDENAVI","CMD":"pull_cityList"}""")
        val cityResp = awaitJson(2_500) {
            it.json.optString("func") == "INSIDENAVI"
        }?.json
        logBoth("INSIDENAVI pull_cityList: ${cityResp?.toString() ?: "无回包"}")

        sendControlJson("""{"msg_id":27,"func":"INSIDENAVI","CMD":"remove_cache"}""")
        val rmCacheResp = awaitJson(2_500) {
            it.json.optString("func") == "INSIDENAVI"
        }?.json
        logBoth("INSIDENAVI remove_cache: ${rmCacheResp?.toString() ?: "无回包"}")

        // WALLPAPER 放最后（1.0.3 固件不支持，无响应）
        queryAct1("WALLPAPER")
        sendAct("WALLPAPER", 5)
        sendAct("WALLPAPER", 6)

        val after = queryAct1("THEME") ?: queryAct1("OTA", ""","type":0""")
        val summary = if (after != null) {
            val disk = after.optLong("diskspace", -1)
            val theme = after.optLong("themespace", -1)
            val delta = if (beforeDisk >= 0 && disk >= 0) disk - beforeDisk else 0L
            "清理后可用: ${fmtMb(disk)}（变化 ${if (delta >= 0) "+" else ""}$delta B）· 主题占用: ${fmtMb(theme)}"
        } else {
            "清理指令已发送（详见日志）"
        }
        logBoth("诊断汇总: $summary")
        listener.onState(summary)
        listener.onDone()
        stop()
    }

    private fun runCleanNaviCache() {
        fun fmtMb(bytes: Long): String = if (bytes < 0) "$bytes" else "%.2f MB".format(bytes / 1024.0 / 1024.0)
        listener.onState("1/3 查询清理前空间…")
        sendControlJson("""{"msg_id":27,"func":"THEME","act":1}""")
        val beforeDisk = awaitJson(5_000) {
            it.json.optString("func") == "THEME" && it.json.optInt("act") == 1
        }?.json?.optLong("diskspace", -1) ?: -1L
        logBoth("清理导航缓存前 diskspace=${fmtMb(beforeDisk)}")

        listener.onState("2/3 查询离线地图列表并清理导航缓存…")
        sendControlJson("""{"msg_id":27,"func":"INSIDENAVI","CMD":"pull_cityList"}""")
        val cities = awaitJson(2_500) { it.json.optString("func") == "INSIDENAVI" }?.json
        logBoth("INSIDENAVI pull_cityList: ${cities?.toString() ?: "无回包"}")

        sendControlJson("""{"msg_id":27,"func":"INSIDENAVI","CMD":"remove_cache"}""")
        val rmResp = awaitJson(4_000) { it.json.optString("func") == "INSIDENAVI" }?.json
        logBoth("INSIDENAVI remove_cache: ${rmResp?.toString() ?: "无回包"}")
        Thread.sleep(300)

        listener.onState("3/3 查询清理后空间…")
        sendControlJson("""{"msg_id":27,"func":"THEME","act":1}""")
        val afterDisk = awaitJson(5_000) {
            it.json.optString("func") == "THEME" && it.json.optInt("act") == 1
        }?.json?.optLong("diskspace", -1) ?: -1L

        val summary = "导航缓存清理完成：可用 ${fmtMb(afterDisk)}（清理前 ${fmtMb(beforeDisk)}）"
        logBoth(summary)
        listener.onState(summary)
        listener.onDone()
        stop()
    }

    private fun runOverwriteStaging(func: String) {
        val dir = File(ctx.cacheDir, "staging_clean_${func.lowercase()}").apply { mkdirs() }
        val dummyIni = File(dir, "config.ini").apply {
            val content = if (func == "WALLPAPER") {
                "[wallpaper]\nWallpaperName=Clean\nCustomName=Clean\nVersion=0.0.1\n"
            } else {
                "ThemeName=\"Clean\"\nCustomName=\"Clean\"\n"
            }
            writeText(content, Charsets.UTF_8)
        }
        // 22-byte minimal valid empty ZIP (EOCD record)
        val dummyZip = File(dir, "package.zip").apply {
            writeBytes(
                byteArrayOf(
                    0x50, 0x4B, 0x05, 0x06, 0x00, 0x00, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                ),
            )
        }
        val taskId = "clean000000000000001"
        fun fmtMb(bytes: Long): String = if (bytes < 0) "$bytes" else "%.2f MB".format(bytes / 1024.0 / 1024.0)

        listener.onState("1/4 查询 $func 空间与旧任务…")
        val act1Before = queryStatusAndClearStale(taskId) ?: return
        val beforeDisk = act1Before.optLong("diskspace", -1)
        logBoth("$func 覆盖前 diskspace=${fmtMb(beforeDisk)} ($beforeDisk B)")

        listener.onState("2/4 下发清理占位任务 (act=2)…")
        sendControlJson("""{"msg_id":27,"func":"$func","act":2,"task":"$taskId"}""")
        val act2 = awaitJson(10_000) {
            it.json.optString("func") == func && it.json.optInt("act") == 2
        } ?: run {
            fail("等待车机确认任务 (act=2) 超时")
            return
        }
        if (act2.json.optInt("result", 0) != 0) {
            fail("车机拒绝任务 (act=2 result=${act2.json.optInt("result")})")
            return
        }

        sendControlJson("""{"msg_id":27,"func":"$func","act":4,"type":0}""")
        val act4Pre = awaitJson(10_000) {
            it.json.optString("func") == func && it.json.optInt("act") == 4
        } ?: run {
            fail("等待车机状态检查 (act=4 type=0) 超时")
            return
        }
        if (act4Pre.json.optInt("speed", 0) > 0 || act4Pre.json.optInt("gears", 0) > 0) {
            fail("请先停车并挂空档/驻车后再执行")
            return
        }

        listener.onState("3/4 覆盖 $func 暂存区 config.ini + 22B package.zip…")
        val r1 = transferSingleFile(dummyIni, "config.ini", isLast = false) ?: return
        if (r1 == FileResult.NEXT_FILE) {
            transferSingleFile(dummyZip, "package.zip", isLast = true) ?: return
        }

        listener.onState("4/4 发送 $func act=5 取消并清理暂存区（不触发安装）…")
        sendControlJson("""{"msg_id":27,"func":"$func","act":5}""")
        val act5 = awaitJson(5_000) {
            it.json.optString("func") == func && it.json.optInt("act") == 5
        }?.json
        logBoth("$func act=5 清理回包：${act5?.toString() ?: "无回包"}")
        Thread.sleep(300)

        sendControlJson("""{"msg_id":27,"func":"THEME","act":1}""")
        val act1After = awaitJson(5_000) {
            it.json.optString("func") == "THEME" && it.json.optInt("act") == 1
        }?.json
        val afterDisk = act1After?.optLong("diskspace", -1) ?: -1L
        val afterTheme = act1After?.optLong("themespace", -1) ?: -1L
        val summary = "$func 暂存区覆盖清理完成：可用 ${fmtMb(afterDisk)}（清理前 ${fmtMb(beforeDisk)}），主题占用 ${fmtMb(afterTheme)}"
        logBoth(summary)
        listener.onState(summary)
        listener.onDone()
        stop()
    }

    private fun runStateMachine(pkg: ThemePackageInfo) {
        fun fmtMb(bytes: Long): String = if (bytes < 0) "$bytes" else "%.2f MB".format(bytes / 1024.0 / 1024.0)
        val taskId = pkg.md5.ifBlank { pkg.packageMd5 }.take(20).ifBlank { "10000c21f4237b145a98" }
        if (!pkg.md5Matched) {
            logBoth("警告：config.ini 里的 Md5 与 package.zip 实际 MD5 不一致，车机可能校验失败")
        }

        // 1. act=1 查询车机存储空间与残留任务
        step(1, "${mode.func} act=1 查询空间与状态")
        var act1 = queryStatusAndClearStale(taskId) ?: return
        val diskSpace = act1.optLong("diskspace", 0)
        val spst = act1.optInt("spst", 0)
        if (diskSpace == -1L || spst == 1) {
            fail("车机存储空间不足或磁盘异常（diskspace=$diskSpace, spst=$spst）")
            return
        }
        // 按官方 ThemeDetailActivity 的算法：
        //   sendSize = themeFileSize + iniFileSize
        //   installRequiredSize = totalFileSize + themeFileSize + iniFileSize
        //   要求 diskspace > sendSize，且 diskspace + themespace > installRequiredSize
        // 空间不足时车机可能卡在“主题UI换肤”动画里，直接阻止上传。
        val configSize = pkg.configFile.length()
        val sendSize = pkg.packageSize + configSize
        val installSize = pkg.installSize.takeIf { it > 0 } ?: pkg.packageSize
        val installRequired = installSize + configSize + sendSize
        val themeSpace = act1.optLong("themespace", 0L).coerceAtLeast(0L)
        val totalAvailable = diskSpace + themeSpace
        if (diskSpace <= sendSize || totalAvailable <= installRequired) {
            fail(
                "车机空间不足：可用 ${fmtMb(diskSpace)} + 主题分区 ${fmtMb(themeSpace)}，" +
                    "发送需 ${fmtMb(sendSize)}，安装需 ${fmtMb(installRequired)}；" +
                    "已阻止上传，避免车机卡在换肤动画。请先清理车机主题暂存区，或改用精简主题",
            )
            return
        }

        // 2. act=2 下发任务号
        step(2, "${mode.func} act=2 下发任务")
        sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":2,"task":"$taskId"}""")
        val act2 = awaitJson(10_000) {
            it.json.optString("func") == mode.func && it.json.optInt("act") == 2
        } ?: run {
            fail("等待车机确认任务 (act=2) 超时")
            return
        }
        val act2Result = act2.json.optInt("result", 0)
        if (act2Result != 0) {
            fail("车机拒绝任务下发 (act=2 result=$act2Result)")
            return
        }

        // 3. act=4 type=0 车辆安全状态检查
        step(3, "${mode.func} act=4 type=0 车辆条件检查")
        sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":4,"type":0}""")
        val act4Pre = awaitJson(10_000) {
            it.json.optString("func") == mode.func && it.json.optInt("act") == 4 &&
                it.json.optInt("type", 0) == 0
        } ?: run {
            fail("等待车机状态检查 (act=4 type=0) 超时")
            return
        }
        val gears = act4Pre.json.optInt("gears", 0)
        val speed = act4Pre.json.optInt("speed", 0)
        val power = act4Pre.json.optInt("power", -1)
        val autoPowerOff = act4Pre.json.optInt("auto_power_off_state", 0)
        logBoth("车机状态：power=$power, gears=$gears, speed=$speed, autoOff=$autoPowerOff")
        if (speed > 0) {
            fail("请先停车（当前车速 $speed）后再上传")
            return
        }
        if (gears != -1 && gears != 0 && gears != 255) {
            fail("请先挂入驻车/空档（当前 gears=$gears，有效值 -1/0/255）后再上传")
            return
        }
        if (autoPowerOff == 1) {
            // 对齐官方 ThemeEventManager.autoOffPower() / ab.U()：防止安装中途自动下电
            logBoth("检测到自动下电已开启，发送 OTA act=7 防休眠")
            sendControlJson("""{"msg_id":27,"func":"OTA","act":7}""")
        }

        // 4. 19000 逐个传输 config.ini 与 package.zip
        // 文件名必须符合官方 <ThemeID>_<ver>_theme_<md5前10>_config.ini / _package.zip，
        // 车机靠文件名区分主题/壁纸和 config/package；用外层 zip 里的裸名会被当成“还没收齐”。
        val (configName, packageName) = pkg.transferNames()
        logBoth("上传文件名：$configName / $packageName")
        step(4, "19000 传输配置文件 $configName")
        val r1 = transferSingleFile(pkg.configFile, configName, isLast = false) ?: return
        if (r1 == FileResult.NEXT_FILE) {
            step(5, "19000 传输资源包 $packageName")
            val r2 = transferSingleFile(pkg.packageFile, packageName, isLast = true) ?: return
            if (r2 == FileResult.NEXT_FILE) {
                logBoth("车机收到 package 后仍回 result=2（还在等下一个文件），继续触发校验")
            }
        }

        // 5. 官方在文件收完后会再发一次 act=4 type=0 复查车辆状态，车机收到后才接受 type=1
        step(6, "${mode.func} act=4 type=0 传输完成，复查车辆状态")
        sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":4,"type":0}""")
        val act4Post = awaitJson(10_000) {
            it.json.optString("func") == mode.func && it.json.optInt("act") == 4 &&
                it.json.optInt("type", 0) == 0
        }
        if (act4Post != null) {
            val g = act4Post.json.optInt("gears", 0)
            val v = act4Post.json.optInt("speed", 0)
            logBoth("传输后车机状态：power=${act4Post.json.optInt("power", -1)}, gears=$g, speed=$v")
            if (v > 0) {
                fail("传输完成但车辆在移动（speed=$v），未触发安装")
                return
            }
            if (g != -1 && g != 0 && g != 255) {
                fail("传输完成但车辆不在驻车/空档（gears=$g），未触发安装")
                return
            }
        } else {
            logBoth("未收到传输后复查回包，直接触发校验安装")
        }

        // 6. act=4 type=1 触发校验与安装
        step(7, "${mode.func} act=4 type=1 开始校验与安装")
        sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":4,"type":1}""")
        val act4Install = awaitJson(30_000) {
            it.json.optString("func") == mode.func && it.json.optInt("act") == 4 &&
                it.json.optInt("type", 1) == 1
        } ?: run {
            fail("等待车机校验安装 (act=4 type=1) 30 秒超时；车机可能仍在处理上一次失败任务，请断电重启仪表后再试")
            return
        }
        val installRet = act4Install.json.optInt("result", 0)
        if (installRet != 0) {
            fail("车机校验安装包失败 (act=4 type=1 result=$installRet)")
            return
        }

        // 7. 等待车机合成安装完成（官方 21~25 秒后才会给出 upresult）
        installSubmitted = true
        step(8, "车机校验完成，正在安装${mode.label}…")
        when (waitInstallComplete(taskId)) {
            InstallState.SUCCESS -> {
                sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":6}""")
                reportCloud(true)
                listener.onProgress("安装完成", totalBytes, totalBytes)
                listener.onState("${mode.label}安装成功")
                listener.onDone()
                stop()
            }
            InstallState.FAILED -> return
            InstallState.SUBMITTED -> {
                stop()
            }
        }
    }

    private fun sendAndAwaitAct1(func: String): JSONObject? {
        repeat(4) {
            if (!running) return null
            sendControlJson("""{"msg_id":27,"func":"$func","act":1}""")
            // 车机只会用“当前活动任务”的 func 回包：壁纸任务没清掉时，
            // 即使发的是 THEME，回包 func 也会是 WALLPAPER。不能按 func 过滤。
            val hit = awaitJson(2_500) {
                it.json.optInt("act") == 1 && it.json.has("upresult")
            }?.json
            if (hit != null) return hit
        }
        return null
    }

    private fun queryStatusAndClearStale(taskId: String): JSONObject? {
        repeat(3) { attempt ->
            val resp = sendAndAwaitAct1(mode.func) ?: run {
                fail("等待车机响应 ${mode.func} act=1 超时（车机未应答或不支持 ${mode.func}）")
                return null
            }
            val respFunc = resp.optString("func").ifBlank { mode.func }
            val upresult = resp.optInt("upresult", -1)
            val oldTask = resp.optString("task", "")
            val hasStale = (upresult == 2 || upresult == 3) ||
                (oldTask.isNotBlank() && oldTask != "NULL" && oldTask != taskId)
            // 回包 func 和请求不一致，说明车机还卡在另一个任务（常见：WALLPAPER）。
            if (respFunc != mode.func && hasStale) {
                logBoth("车机当前任务是 $respFunc（task=$oldTask, upresult=$upresult），先清理")
                sendControlJson("""{"msg_id":27,"func":"$respFunc","act":5}""")
                awaitJson(5_000) { it.json.optInt("act") == 5 }
                sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":5}""")
                awaitJson(5_000) { it.json.optInt("act") == 5 }
                Thread.sleep(300)
                return@repeat
            }
            if (attempt == 0 && hasStale) {
                when (upresult) {
                    0 -> logBoth("上一个${mode.label}任务已安装成功 (task=$oldTask)")
                    1 -> logBoth("上一个${mode.label}任务安装失败 (task=$oldTask)")
                    2 -> logBoth("车机仍在传输上一个任务 (task=$oldTask)，先取消")
                    3 -> logBoth("车机已收齐上一个任务但未安装 (task=$oldTask)，先清理暂存区")
                    else -> logBoth("车机有未完成任务 ($oldTask, upresult=$upresult)，发送 act=5 取消")
                }
                sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":5}""")
                awaitJson(8_000) {
                    it.json.optInt("act") == 5
                }
                if (upresult == 1 || upresult == 3) {
                    sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":6}""")
                    awaitJson(5_000) { it.json.optInt("act") == 6 }
                }
                Thread.sleep(300)
                return@repeat
            }
            return resp
        }
        fail("无法清理车机旧任务状态")
        return null
    }

    private fun transferSingleFile(file: File, name: String, isLast: Boolean): FileResult? {
        if (!file.isFile || file.length() <= 0) {
            fail("$name 不存在或为空")
            return null
        }
        val chunkCount = ThemeFileProtocol.chunkCount(file.length())
        val baseSent = sent.get()

        repeat(2) { attempt ->
            listener.onLog("发送文件头 $name (${file.length()} 字节, $chunkCount 片)")
            writeFileBytes(ThemeFileProtocol.fileHeader(name, file.length()))

            val ack = awaitJson(10_000) {
                it.json.optInt("msg_id") == 10 && it.json.optInt("item") == 12
            } ?: run {
                fail("等待车机确认文件头 ($name, item=12) 超时")
                return null
            }
            val crc = ack.json.optInt("crc", -1)
            if (crc != 0) {
                fail("车机文件头校验未通过 ($name, crc=$crc)")
                return null
            }

            sendChunks(file, name, baseSent, null)
            Thread.sleep(100)
            writeFileBytes(ThemeFileProtocol.end())

            // 等待 item=13 (loss 补包) 或 act=3 (单文件/全部完成)
            val deadline = System.currentTimeMillis() + 60_000
            while (running && System.currentTimeMillis() < deadline) {
                val msg = events.poll(1000, TimeUnit.MILLISECONDS) ?: continue
                val j = msg.json
                val msgId = j.optInt("msg_id")
                val func = j.optString("func")
                val act = j.optInt("act", -1)

                if (msgId == 10 && j.optInt("item") == 13) {
                    val loss = j.optJSONArray("loss") ?: JSONArray()
                    if (loss.length() == 1 && loss.optInt(0) == -1) {
                        listener.onLog("$name 车机要求重传整个文件 (loss=[-1])")
                        sent.set(baseSent)
                        break // 跳出内层，外层 repeat 重发文件头
                    }
                    if (loss.length() > 0) {
                        val wanted = HashSet<Int>()
                        for (i in 0 until loss.length()) wanted.add(loss.optInt(i))
                        listener.onLog("$name 补发丢包分片：$wanted")
                        sendChunks(file, name, baseSent, wanted)
                        Thread.sleep(100)
                        writeFileBytes(ThemeFileProtocol.end())
                    }
                    continue
                }

                // 部分车机在 19000 文件校验后会在 17818 返回 func="OTA", act=3 (而非 func=mode.func)
                if ((func == mode.func || func == "OTA") && act == 3) {
                    val res = j.optInt("result", -1)
                    return when (res) {
                        0 -> FileResult.DONE_ALL
                        2 -> if (isLast) FileResult.DONE_ALL else FileResult.NEXT_FILE
                        else -> {
                            fail("车机文件校验失败 ($name, $func act=3 result=$res)")
                            null
                        }
                    }
                }

                // 兼容 19000 上返回的 msg_id=27 act=3 (OtaJsonMsgManager.java)
                if (msg.port == 19000 && msgId == 27 && act == 3) {
                    val res = j.optInt("result", -1)
                    if (res == 1) {
                        return if (isLast) FileResult.DONE_ALL else FileResult.NEXT_FILE
                    }
                    fail("19000 校验失败 ($name, result=$res)")
                    return null
                }

                if (func == mode.func && act == 1 && j.optInt("upresult", -1) == 1) {
                    fail("车机返回上传失败 (upresult=1)")
                    return null
                }
            }

            if (attempt == 1) {
                fail("等待 $name 传输确认超时")
                return null
            }
        }
        return null
    }

    private fun sendChunks(
        file: File,
        name: String,
        baseSent: Long,
        onlyIndices: Set<Int>?,
    ) {
        FileInputStream(file).use { fis ->
            val buf = ByteArray(ThemeFileProtocol.CHUNK_SIZE)
            var index = 0
            var fileSent = 0L
            while (running) {
                val n = fis.read(buf)
                if (n <= 0) break
                if (onlyIndices == null || onlyIndices.contains(index)) {
                    writeFileBytes(ThemeFileProtocol.chunk(index, buf, 0, n))
                }
                if (onlyIndices == null) {
                    fileSent += n.toLong()
                    val now = baseSent + fileSent
                    sent.set(now)
                    listener.onProgress(name, now, totalBytes)
                }
                index++
            }
        }
    }

    private fun waitInstallComplete(taskId: String): InstallState {
        // 对齐官方 ThemeEventManager：合成保护窗口 21~25s，总超时 ~85s
        val deadline = System.currentTimeMillis() + 85_000
        var nextPoll = System.currentTimeMillis() + 22_000
        var loggedBroken = false
        while (running && System.currentTimeMillis() < deadline) {
            val msg = events.poll(1000, TimeUnit.MILLISECONDS)
            if (msg != null) {
                val j = msg.json
                if (j.optInt("act") == 1) {
                    val func = j.optString("func")
                    val upresult = j.optInt("upresult", -1)
                    val task = j.optString("task")
                    if (func != mode.func) {
                        logBoth("安装等待中收到 $func 状态（task=$task, upresult=$upresult），忽略")
                    } else {
                        when (upresult) {
                            0 -> {
                                logBoth("车机回报 upresult=0，${mode.label}安装成功（task=$task）")
                                return InstallState.SUCCESS
                            }
                            1 -> {
                                sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":5}""")
                                fail("车机安装${mode.label}失败 (upresult=1, task=$task)；请断电重启仪表后再试")
                                return InstallState.FAILED
                            }
                            2 -> logBoth("车机仍在传输 ($task)，继续等待")
                            3 -> logBoth("车机传输完成 ($task)，等待安装结果")
                            else -> logBoth("车机状态 task=$task, upresult=$upresult")
                        }
                    }
                }
            }
            val now = System.currentTimeMillis()
            if (now >= nextPoll) {
                nextPoll = now + 5_000
                try {
                    sendControlJson("""{"msg_id":27,"func":"${mode.func}","act":1}""")
                } catch (t: Throwable) {
                    // 安装已受理后车机会重启并主动断开 17818；这不是上传失败。
                    if (!loggedBroken) {
                        loggedBroken = true
                        logBoth("车机连接已断开（正在重启安装）：${t.message}")
                    }
                    if (running) {
                        listener.onInstalledPending("安装已提交，仪表重启后请查看主题")
                    }
                    return InstallState.SUBMITTED
                }
            }
        }
        if (running) {
            listener.onInstalledPending("安装已提交，但未收到仪表结果；请查看仪表是否已重启")
        }
        return InstallState.SUBMITTED
    }

    private fun awaitJson(timeoutMs: Long, predicate: (IncomingJson) -> Boolean): IncomingJson? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running && System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(50)
            val msg = events.poll(minOf(remaining, 500), TimeUnit.MILLISECONDS) ?: continue
            if (predicate(msg)) return msg
        }
        return null
    }

    private fun logBoth(msg: String) {
        LogSink.line("THEME", msg)
        listener.onLog(msg)
    }

    private fun step(n: Int, text: String) {
        listener.onState("步骤 $n/8：$text")
        logBoth("步骤 $n/8：$text")
    }

    private fun sendControlJson(json: String) {
        val out = controlOut ?: throw IllegalStateException("17818 未连接")
        sendJson(17818, out, controlOutLock, json)
    }

    private fun sendJson(port: Int, output: OutputStream, lock: Any, json: String) {
        logBoth("$port>> $json")
        val bytes = Codec.jsonFrame(json)
        LogSink.raw("THEME_$port", "TX", bytes)
        synchronized(lock) {
            output.write(bytes)
            output.flush()
        }
    }

    private fun writeFileBytes(bytes: ByteArray) {
        val out = fileOut ?: throw IllegalStateException("19000 未连接")
        synchronized(fileOutLock) {
            out.write(bytes)
            out.flush()
        }
    }

    private fun copyBlock(text: String, out: ByteArray, offset: Int) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val n = minOf(bytes.size, 128)
        bytes.copyInto(out, offset, 0, n)
    }

    private fun fail(message: String) {
        if (!running) return
        running = false
        reportCloud(false)
        LogSink.line("THEME_ERR", message)
        LogSink.close()
        listener.onError(message)
        listener.onState("失败：$message")
        Log.e("ThemeUpload", message)
        closeQuietly(controlSocket)
        closeQuietly(fileSocket)
        closeQuietly(controlServer)
        closeQuietly(fileServer)
        controlConnected.countDown()
        fileConnected.countDown()
    }

    private fun reportCloud(success: Boolean) {
        if (cloudReported) return
        cloudReported = true
        if (action != ThemeServerAction.UPLOAD || mode != ThemeUploadMode.THEME) return
        val p = pkg ?: return
        val task = p.md5.ifBlank { p.packageMd5 }.take(20)
        if (task.isBlank()) return
        listener.onLog(if (success) "正在向云端上报安装成功…" else "正在向云端上报安装失败…")
        ThemeCloud.reportInstallResult(ctx, task, p.cloudThemeVersion(), success)
    }

    private fun closeQuietly(c: AutoCloseable?) {
        try {
            c?.close()
        } catch (ignored: Throwable) {
        }
    }
}
