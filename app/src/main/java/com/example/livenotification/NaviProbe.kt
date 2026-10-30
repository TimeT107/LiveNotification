package com.example.livenotification

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 导航抓取的**诊断状态**（全内存，供「导航抓取诊断」页显示）。
 *
 * ============ 为什么需要它 ============
 * 高德转向抓取是三段链路：
 *   ① 高德进程里 hook 装上（依赖 LSPosed 作用域勾了高德）
 *   ② 命中原始片段 → 广播回本应用
 *   ③ 本应用解析 → 发 chip
 * 任何一段断了，界面上看到的都是同一个症状：「步行导航中」这种兜底文案。
 * 没有 adb 时完全没法区分是哪一段断的 —— 所以这里把三段的证据都留痕：
 *   · [recordHello]  高德进程 hook 装载时会发一条心跳（没有心跳 = 作用域没勾 / 没重启高德）
 *   · [recordSample] 每条回传原始片段 + 解析结果
 *   · [lastParse]    最近一次解析出的转向/距离/路名
 */
object NaviProbe {

    data class Hello(val at: Long, val process: String)

    data class Sample(
        val at: Long,
        val kind: String,
        val raw: String,
        /** 解析结果摘要（turn/road/米）；空串表示没解析出东西 */
        val parsed: String
    )

    private const val MAX_SAMPLES = 40
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    var hello: Hello? = null
        private set

    @Volatile
    var lastParse: String = ""
        private set

    @Volatile
    var sampleCount: Int = 0
        private set

    private val samples = ArrayDeque<Sample>()

    fun recordHello(process: String) {
        hello = Hello(System.currentTimeMillis(), process)
    }

    @Synchronized
    fun recordSample(kind: String, raw: String, parsed: String) {
        sampleCount++
        samples.addLast(Sample(System.currentTimeMillis(), kind, raw, parsed))
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
        if (parsed.isNotBlank()) lastParse = parsed
    }

    @Synchronized
    fun snapshot(): List<Sample> = samples.toList().asReversed()

    @Synchronized
    fun clear() {
        samples.clear()
        sampleCount = 0
        lastParse = ""
    }

    fun logFile(context: Context): File =
        File(File(context.filesDir, "navi").apply { mkdirs() }, "navi_raw.log")

    fun formatTime(at: Long): String = fmt.format(Date(at))

    /** 生成一份可分享的诊断报告（比 log 更好读：链路三段分开写） */
    fun buildReport(context: Context): File = runCatching {
        val dir = File(context.filesDir, "navi").apply { mkdirs() }
        val f = File(dir, "navi_probe.txt")
        val sb = StringBuilder()
        sb.appendLine("======== LiveNotification 导航抓取诊断 ========")
        sb.appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        sb.appendLine("设备: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        sb.appendLine("系统: Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
        sb.appendLine("ROM : ${android.os.Build.DISPLAY}")
        sb.appendLine("-----------------------------------------------")
        val h = hello
        if (h == null) {
            sb.appendLine("① 高德进程 hook：**没有收到心跳**")
            sb.appendLine("  → LSPosed 作用域里没有勾上「高德地图」，或者勾了但高德没重启过。")
        } else {
            sb.appendLine("① 高德进程 hook：已装载 @ ${formatTime(h.at)} 进程=${h.process}")
        }
        sb.appendLine("② 回传样本：共 $sampleCount 条（下面保留最近 ${snapshot().size} 条）")
        sb.appendLine("③ 最近解析：${lastParse.ifBlank { "（无）" }}")
        sb.appendLine("-----------------------------------------------")
        sb.appendLine("原始片段（最新在上）：")
        snapshot().forEach {
            sb.appendLine("[${formatTime(it.at)}] (${it.kind}) ${it.raw}")
            if (it.parsed.isNotBlank()) sb.appendLine("     ↳ 解析: ${it.parsed}")
        }
        val raw = logFile(context)
        if (raw.exists()) {
            sb.appendLine("-----------------------------------------------")
            sb.appendLine("navi_raw.log 全量（最近 200 行）：")
            sb.appendLine(raw.readText())
        }
        f.writeText(sb.toString())
        f
    }.getOrElse { File(context.filesDir, "navi_probe_failed.txt") }
}
