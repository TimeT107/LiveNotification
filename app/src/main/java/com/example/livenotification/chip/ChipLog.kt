package com.example.livenotification.chip

import android.util.Log
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * chip 实验性定位 hook 的日志出口。
 *
 * 与锁屏小组件的 [com.example.livenotification.lockwidgets.WidgetLog]、锁屏岛的
 * [com.example.livenotification.island.util.IslandLog] 保持同一套三路输出约定：
 * logcat（tag: LiveChip）/ LSPosed 日志 / SystemUI files 目录下的独立文件。
 *
 * 独立文件 + 独立 tag，是为了让「点 chip 展开」这条链路的问题不淹没在
 * 另外两个模块的日志里。
 */
object ChipLog {

    const val TAG = "LiveChip"

    private const val FILE_NAME = "livechip.log"
    private const val MAX_BYTES = 256 * 1024L

    @Volatile
    private var logFile: File? = null

    @Volatile
    var verbose: Boolean = true

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(dir: File?) {
        if (dir == null) return
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            logFile = File(dir, FILE_NAME)
        }
    }

    fun logFilePath(): String = logFile?.absolutePath ?: "(未初始化)"

    /** 里程碑：无论 verbose 与否都写，用来证明「新代码到底有没有跑起来」 */
    fun mark(message: String) {
        val line = "★ $message"
        Log.i(TAG, line)
        xposed(line)
        write("M", line)
    }

    fun i(message: String) {
        Log.i(TAG, message)
        if (verbose) {
            xposed(message)
            write("I", message)
        }
    }

    fun w(message: String) {
        Log.w(TAG, message)
        xposed("[warn] $message")
        write("W", message)
    }

    fun e(message: String) {
        Log.e(TAG, message)
        xposed("[error] $message")
        write("E", message)
    }

    fun e(message: String, t: Throwable) {
        Log.e(TAG, message, t)
        xposed("[error] $message -> $t")
        write("E", "$message -> $t")
        runCatching {
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            write("E", sw.toString())
        }
    }

    private fun xposed(message: String) {
        runCatching { XposedBridge.log("$TAG: $message") }
    }

    @Synchronized
    private fun write(level: String, message: String) {
        val f = logFile ?: return
        runCatching {
            if (f.exists() && f.length() > MAX_BYTES) {
                val backup = File(f.parentFile, "$FILE_NAME.1")
                if (backup.exists()) backup.delete()
                f.renameTo(backup)
            }
            val ts = timeFormat.format(Date())
            f.appendText("$ts $level/$message\n", Charsets.UTF_8)
        }
    }
}
