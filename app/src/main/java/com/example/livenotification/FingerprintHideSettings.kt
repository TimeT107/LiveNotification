package com.example.livenotification

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 「隐藏锁屏指纹图标」开关。
 *
 * 只隐藏**图标显示**（DeviceEntryIconView / UdfpsKeyguardView 的可见性），
 * 不碰 udfps 传感器与 UdfpsView 的触摸路由 —— 手放到指纹区域照样能解锁。
 *
 * 开关状态通过交换文件在主 App 与 SystemUI 进程之间同步
 * （同 chip_replace.json 的通道）：/sdcard/Android/data/<包名>/files/fingerprint_hide.json。
 *
 * 默认关闭：这是锁屏视觉的大改动，用户应显式开启。
 */
object FingerprintHideSettings {

    private const val TAG = "FingerprintHideSettings"

    private const val PREFS = "fingerprint_hide"
    private const val KEY_ENABLED = "enabled"

    private const val FILE_NAME = "fingerprint_hide.json"

    fun readEnabled(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_ENABLED)) {
            return sp.getBoolean(KEY_ENABLED, false)
        }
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
            val dirs = ArrayList<File>()
            context.getExternalFilesDir(null)?.let { dirs.add(it) }
            dirs.add(File("/sdcard", "Android/data/com.example.livenotification/files"))
            dirs.add(File("/sdcard", "Android/media/com.example.livenotification"))
            for (dir in dirs) {
                runCatching {
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, FILE_NAME)
                    file.writeText(json.toString())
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

    // ------------------------------------------------------------------
    // SystemUI 进程侧读取（带 5s 缓存）
    // ------------------------------------------------------------------

    @Volatile
    private var cachedValue: Boolean = false

    @Volatile
    private var cachedAt: Long = 0L

    private const val CACHE_TTL_MS = 5000L

    /** SystemUI hook 调用：读交换文件（5 秒缓存）。 */
    @JvmStatic
    fun readEnabledForHook(): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedAt < CACHE_TTL_MS) return cachedValue
        cachedAt = now
        val candidates = listOf(
            File("/sdcard/Android/data/com.example.livenotification/files/$FILE_NAME"),
            File("/sdcard/Android/media/com.example.livenotification/$FILE_NAME"),
        )
        for (file in candidates) {
            if (!file.exists()) continue
            val v = runCatching {
                JSONObject(file.readText()).optBoolean("enabled", false)
            }.getOrNull()
            if (v != null) {
                cachedValue = v
                return v
            }
        }
        return cachedValue
    }
}
