package com.example.livenotification

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 「通知栏隐藏音乐卡片」开关。
 *
 * 我们软件自己发的那条音乐通知（promoted ongoing）在锁屏渲染成 chip，
 * 但同时也会在通知栏里占一张卡。这个开关让 SystemUI 把这条通知的
 * shade 行隐藏掉，锁屏 chip 不受影响（hook 见 SHADE.ROW.HIDE）。
 *
 * 开关状态通过**交换文件**在主 App 与 SystemUI 进程之间同步
 * （同 chip_replace.json 的通道）：/sdcard/Android/data/<包名>/files/hide_own_card.json。
 *
 * 默认开启：用户明确要求通知栏不出现自家音乐卡。
 */
object ShadeHideSettings {

    private const val TAG = "ShadeHideSettings"

    private const val PREFS = "shade_hide"
    private const val KEY_ENABLED = "enabled"

    private const val FILE_NAME = "hide_own_card.json"

    fun settingsFile(context: Context): File {
        val external = context.getExternalFilesDir(null)
        val dir = external ?: context.filesDir
        return File(dir, FILE_NAME)
    }

    fun readEnabled(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_ENABLED)) {
            return sp.getBoolean(KEY_ENABLED, true)
        }
        return readFromFile(context) ?: true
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
                JSONObject(file.readText()).optBoolean("enabled", true)
            }.getOrNull()
        }
        return null
    }

    // ------------------------------------------------------------------
    // SystemUI 进程侧读取（带 5s 缓存，避免通知每秒 rebind 都打 IO）
    // ------------------------------------------------------------------

    @Volatile
    private var cachedValue: Boolean = true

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
                JSONObject(file.readText()).optBoolean("enabled", true)
            }.getOrNull()
            if (v != null) {
                cachedValue = v
                return v
            }
        }
        return cachedValue
    }
}
