package com.example.livenotification

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * hook 回传原始片段的落盘样本（只保留最近 600 行）。
 *
 * 用途：高德版本间话术/字段名差异大，解析规则必须按真机样本补。
 * 路径：`Android/data/com.example.livenotification/files/navi/navi_raw.log`
 * 调规则时直接 `adb pull` 这个文件即可，不必抓 logcat。
 */
object NaviRawSamples {

    private const val TAG = "NaviBridge"
    private const val MAX_LINES = 600
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun record(context: Context, kind: String, raw: String) {
        runCatching {
            val dir = File(context.filesDir, "navi").apply { mkdirs() }
            val f = File(dir, "navi_raw.log")
            val line = "${fmt.format(Date())} [$kind] ${raw.take(400)}\n"

            val old = if (f.exists()) f.readLines().takeLast(MAX_LINES - 1) else emptyList()
            f.writeText((old + line).joinToString("\n"))
        }.onFailure {
            Log.w(TAG, "写样本失败: ${it.message}")
        }
    }
}
