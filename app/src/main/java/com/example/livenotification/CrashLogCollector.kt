package com.example.livenotification

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志抓取（管理页「崩溃日志抓取」）。
 *
 * ============ 抓什么 ============
 * 1. **crash 缓冲全量**（`logcat -d -b crash`）—— 系统 crash 缓冲只存最近的
 *    FATAL 异常堆栈，SystemUI 崩溃（比如窄岛/指纹 hook 触发的）都在这里，
 *    这是最关键的数据源；
 * 2. **main 缓冲按时间窗过滤** —— 最近 N 分钟内命中关键词的行
 *    （SystemUI / udfps / fingerprint / 本模块 tag / has died / ANR 等），
 *    用来补 crash 缓冲没有的上下文（比如崩溃前的钩子日志）。
 *
 * ============ 产物 ============
 * txt 写到 `Android/data/com.example.livenotification/files/crash/`，
 * UI 上给完整路径 + FileProvider 分享（微信/QQ 直接发文件）。
 */
object CrashLogCollector {

    /** main/system 缓冲里值得抓的关键词（小写包含匹配） */
    private val KEYWORDS = listOf(
        "fatal", "androidruntime", "beginning of crash",
        "systemui", "com.android.systemui",
        "livenotification", "lockscreenisland", "lsposed", "edxposed", "xposed",
        "udfps", "fingerprint", "biometric",
        "force finishing", "has died", "anr in", "watchdog",
        "navlive", "chip"
    )

    /** logcat time 格式行首：MM-DD HH:MM:SS.mmm */
    private val TIME_PREFIX = Regex(
        "^(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})\\.\\d+"
    )

    /** 级别标记：`E/Tag` `W/Tag` 等（紧随时间戳之后） */
    private val LEVEL_PREFIX = Regex("^\\s*([VDIWEF])/")

    data class Result(
        val file: File,
        val crashLines: Int,
        val filteredLines: Int
    )

    fun collect(context: android.content.Context, minutes: Int = 10): Result? {
        return try {
            val crashBuf = runLogcat("-d -b crash -v time")
            val mainBuf = runLogcat("-d -v time")
            val dropbox = collectDropbox()
            val cutoff = System.currentTimeMillis() - minutes * 60_000L

            val filtered = filterRecentKeywords(mainBuf, cutoff)
            val crashLineCount = crashBuf.lines().count { it.isNotBlank() }
            val filteredCount = filtered.size

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = context.getExternalFilesDir("crash") ?: context.filesDir
            val file = File(dir, "crash_$stamp.txt")

            val head = buildString {
                appendLine("======== LiveNotification 崩溃日志抓取 ========")
                appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
                appendLine("设备: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
                appendLine("系统: Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
                appendLine("ROM: ${systemProp("ro.custom.version")} / ${systemProp("ro.build.display.id")}")
                appendLine("指纹: ${android.os.Build.FINGERPRINT}")
                appendLine("抓取窗口: 最近 $minutes 分钟（crash 缓冲为全量）")
                appendLine("===============================================")
                appendLine()
                appendLine("########## PART 0: dropbox 持久化崩溃（重启不丢，含 SystemUI FATAL 堆栈） ##########")
                appendLine(dropbox.ifBlank { "（dropbox 无内容 —— 可能无 root 授权或近期无系统级崩溃记录）" })
                appendLine()
                appendLine("########## PART 1: crash 缓冲（全量，FATAL 堆栈） ##########")
                appendLine(crashBuf.ifBlank { "（crash 缓冲为空 —— 最近没有应用崩溃记录，或崩溃发生在重启前）" })
                appendLine()
                appendLine("########## PART 2: 最近 $minutes 分钟关键日志 ##########")
            }
            val tail = "\n########## END ##########\n"

            file.bufferedWriter(Charsets.UTF_8).use { w ->
                w.write(head)
                filtered.forEach { w.appendLine(it) }
                w.write(tail)
            }

            Result(file, crashLineCount, filteredCount)
        } catch (_: Throwable) {
            null
        }
    }

    /** 供分享/查看使用 */
    fun shareUri(context: android.content.Context, file: File) =
        androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file
        )

    // ============================================================
    // 内部
    // ============================================================

    private fun runLogcat(args: String): String = try {
        val proc = Runtime.getRuntime().exec(arrayOf("logcat") + args.split(" ").toTypedArray())
        proc.inputStream.bufferedReader(Charsets.UTF_8).readText().also {
            proc.waitFor()
        }
    } catch (_: Throwable) {
        ""
    }

    // ============ PART 0：dropbox（2026-10-30 新增） ============
    //
    // 真机教训：SystemUI 因指纹 hook 崩溃循环后用户重启（LSPosed 安全模式），
    // crash 缓冲随重启清空 → 抓取结果为空。而 dropbox 写在 /data/system/
    // dropbox 里，**跨重启存活**，system_app_crash 条目带完整 FATAL 堆栈。
    // 需要 root（su）才能读 —— 本项目目标设备已 root。

    /** 抓取的系统级 dropbox 标签（崩溃/看门狗/重启） */
    private val DROPBOX_TAGS = listOf(
        "system_app_crash",      // SystemUI 等系统应用的 FATAL 崩溃
        "system_server_crash",
        "system_server_watchdog",
        "system_server_anr",
        "SYSTEM_RESTART",
        "system_app_anr"
    )

    /** 每个标签最多保留的行数（dropbox 可能积累很多历史条目） */
    private const val DROPBOX_TAG_LINE_CAP = 800

    private fun runSuCmd(cmd: String): String = try {
        val proc = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        // 必须边跑边读：等 waitFor 结束再读会在大输出（dropbox 可能很大）时
        // 因管道缓冲写满而死锁
        val out = java.util.concurrent.atomic.AtomicReference(StringBuilder())
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine {
                    out.get().appendLine(it)
                }
            } catch (_: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()
        // 防止 su 卡住（弹授权框/无响应）：最多等 8 秒
        val finished = proc.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            proc.destroy()
            reader.join(1000)
        }
        out.get().toString()
    } catch (_: Throwable) {
        ""
    }

    /** 逐标签抓 dropbox 条目；全部为空返回空串 */
    private fun collectDropbox(): String {
        val sb = StringBuilder()
        for (tag in DROPBOX_TAGS) {
            val out = runSuCmd("dumpsys dropbox --print $tag")
            if (out.isBlank()) continue
            val lines = out.lines().let {
                if (it.size > DROPBOX_TAG_LINE_CAP) {
                    it.takeLast(DROPBOX_TAG_LINE_CAP) +
                        listOf("……（超出 $DROPBOX_TAG_LINE_CAP 行，仅保留最近内容）")
                } else it
            }
            sb.appendLine("----- dropbox/$tag -----")
            lines.forEach { sb.appendLine(it) }
            sb.appendLine()
        }
        return sb.toString().trim()
    }

    /**
     * 保留时间窗内的日志：策略是「从第一行命中（错误级别或关键词）起，
     * 窗口内所有行全保留」—— 崩溃分析需要完整上下文，截断式过滤反而丢信息。
     * 输出上限 6000 行（约 1MB），超出截断并标注。
     */
    private fun filterRecentKeywords(log: String, cutoff: Long): List<String> {
        val now = System.currentTimeMillis()
        val calNow = java.util.Calendar.getInstance()
        val window = mutableListOf<String>()
        var started = false
        var truncated = false

        for (line in log.lines()) {
            val m = TIME_PREFIX.find(line)
            if (m == null) {
                // 堆栈续行（Caused by / at ...）没有时间戳，保留判断跟随当前状态
                if (started) window.add(line)
                continue
            }
            val (mo, dd, hh, mm, ss) = m.destructured
            val cal = java.util.Calendar.getInstance().apply {
                // logcat time 不带年份：用当前年做基准（跨月窗口边缘误差可忽略）
                set(
                    calNow.get(java.util.Calendar.YEAR),
                    (mo.toInt() - 1).coerceIn(0, 11),
                    dd.toInt().coerceIn(1, 31),
                    hh.toInt().coerceIn(0, 23),
                    mm.toInt().coerceIn(0, 59),
                    ss.toInt().coerceIn(0, 59)
                )
            }
            val ts = cal.timeInMillis
            if (ts > now + 60_000L || ts < cutoff) continue // 未来1分钟内视为时钟抖动

            val level = LEVEL_PREFIX.find(line)?.groupValues?.get(1)
            val isError = level == "W" || level == "E" || level == "F"
            val hit = KEYWORDS.any { line.lowercase().contains(it) }
            if (!started && (isError || hit)) started = true

            if (started) {
                if (window.size >= 6000) {
                    truncated = true
                    break
                }
                window.add(line)
            }
        }
        if (truncated) window.add("……（超出 6000 行上限，已截断。更早的内容请缩短抓取窗口）")
        return window
    }

    private fun systemProp(key: String): String = try {
        Runtime.getRuntime().exec(arrayOf("getprop", key))
            .inputStream.bufferedReader().readText().trim()
    } catch (_: Throwable) {
        "?"
    }
}
