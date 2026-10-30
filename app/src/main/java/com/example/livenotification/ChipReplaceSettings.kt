package com.example.livenotification

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 「用自绘卡替换所有实时通知」的开关。
 *
 * 开关状态通过**交换文件**在主 App 与 SystemUI 进程之间同步：
 * hook（chip.ChipReplaceHook）运行在 com.android.systemui 进程里，读不到本 App
 * 私有的 SharedPreferences，因此写到外部专属目录
 * /sdcard/Android/data/<包名>/files/chip_replace.json，两个进程都能访问。
 *
 * 默认关闭：这是全局性的系统 UI 改动，用户应显式开启。
 */
object ChipReplaceSettings {

    private const val TAG = "ChipReplaceSettings"

    private const val PREFS = "chip_replace"
    private const val KEY_ENABLED = "enabled"

    private const val FILE_NAME = "chip_replace.json"

    /** 交换文件。优先外部专属目录，取不到退回内部目录（只作兜底）。 */
    fun settingsFile(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val dir = external ?: context.filesDir
        return File(dir, FILE_NAME)
    }

    fun readEnabled(context: Context): Boolean {
        // SharedPreferences 作为主存储，读取快、无 IO
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_ENABLED)) {
            return sp.getBoolean(KEY_ENABLED, false)
        }
        // 首次：从交换文件恢复（例如重装 App 后）
        return readFromFile(context) ?: false
    }

    fun writeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        writeFile(context, enabled)
    }

    private fun writeFile(context: Context, enabled: Boolean) {
        try {
            val json = JSONObject().apply {
                put("enabled", enabled)
                put("updatedAt", System.currentTimeMillis())
            }
            // 双写候选目录：Android/data 在部分 ROM 上拿不到，Android/media 兜底
            val dirs = ArrayList<File>()
            context.getExternalFilesDir(null)?.let { dirs.add(it) }
            dirs.add(File("/sdcard", "Android/data/com.example.livenotification/files"))
            dirs.add(File("/sdcard", "Android/media/com.example.livenotification"))
            for (dir in dirs) {
                runCatching {
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, FILE_NAME)
                    file.writeText(json.toString())
                    // 让 SystemUI 进程（另一个 uid）也能读
                    file.setReadable(true, false)
                    dir.setReadable(true, false)
                    dir.setExecutable(true, false)
                    Log.d(TAG, "写入交换文件: ${file.absolutePath} -> enabled=$enabled")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "写入交换文件失败: ${t.message}")
        }
    }

    private fun readFromFile(context: Context): Boolean? {
        val candidates = listOf(
            context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) },
            File("/sdcard/Android/data/com.example.livenotification/files/$FILE_NAME"),
            File("/sdcard/Android/media/com.example.livenotification/$FILE_NAME"),
        )
        for (file in candidates) {
            if (file == null || !file.exists()) continue
            return runCatching {
                JSONObject(file.readText()).optBoolean("enabled", false)
            }.getOrNull()
        }
        return null
    }
}
