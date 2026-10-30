package com.example.livenotification.lockwidgets

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * 锁屏小组件的配置。
 *
 * ============ 为什么要走"共享快照文件" ============
 *
 * hook 跑在 SystemUI 进程（system uid），设置界面跑在模块进程，两边
 * SharedPreferences 不互通（MODE_WORLD_READABLE 早就被禁了）。
 * 岛那边已经踩过一遍坑，这里直接沿用同一套确定性通道：
 *   1. 设置界面把 `key=value` 文本写到模块的外部目录（两份候选路径）；
 *   2. SystemUI 侧每次轮询按 mtime 判断有没有变，变了就重读。
 */
object WidgetPrefs {

    const val PREFS = "lockwidgets_settings"

    const val KEY_ENABLED = "enabled"
    const val KEY_STYLE = "style"
    const val KEY_SHOW_BATTERY = "show_battery"
    const val KEY_SHOW_DATE = "show_date"

    const val STYLE_GLASS = 0
    const val STYLE_MONET = 1
    const val STYLE_MINIMAL = 2

    const val SETTINGS_FILE = "widgets.txt"

    /** 和岛一致的候选路径（相对外部存储根），SystemUI 侧按顺序读第一个存在的 */
    val CANDIDATE_DIRS = listOf(
        "Android/data/com.example.livenotification/files",
        "Android/media/com.example.livenotification"
    )

    data class Settings(
        // 默认关闭（2026-10-30 用户要求）：模块不该在用户没主动打开的情况下
        // 往锁屏上加任何东西，更不该开机时把用户的「关」改回「开」。
        val enabled: Boolean = false,
        val style: Int = STYLE_GLASS,
        val showBattery: Boolean = true,
        val showDate: Boolean = true,
    )

    // ------------------------------------------------------------------
    // 模块进程：读写 prefs + 写快照
    // ------------------------------------------------------------------

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context): Settings {
        val p = prefs(context)
        return Settings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            style = p.getInt(KEY_STYLE, STYLE_GLASS),
            showBattery = p.getBoolean(KEY_SHOW_BATTERY, true),
            showDate = p.getBoolean(KEY_SHOW_DATE, true),
        )
    }

    fun save(context: Context, settings: Settings) {
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putInt(KEY_STYLE, settings.style)
            .putBoolean(KEY_SHOW_BATTERY, settings.showBattery)
            .putBoolean(KEY_SHOW_DATE, settings.showDate)
            .apply()
    }

    fun encode(settings: Settings): String = buildString {
        append(KEY_ENABLED).append('=').append(settings.enabled).append('\n')
        append(KEY_STYLE).append('=').append(settings.style).append('\n')
        append(KEY_SHOW_BATTERY).append('=').append(settings.showBattery).append('\n')
        append(KEY_SHOW_DATE).append('=').append(settings.showDate).append('\n')
    }

    /**
     * 把配置写成 SystemUI 能读到的那份快照。
     * 候选目录各写一份：`Android/data` 在部分 ROM 上拿不到，
     * `Android/media` 在另一些 ROM 上又不可写 —— 双写才稳。
     */
    fun pushSnapshot(context: Context, settings: Settings): Boolean {
        val bytes = encode(settings).toByteArray(Charsets.UTF_8)
        var written = false
        val dirs = ArrayList<File>()
        context.getExternalFilesDir(null)?.let { dirs.add(it) }
        CANDIDATE_DIRS.forEach { dirs.add(File("/sdcard", it)) }
        for (dir in dirs) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                File(dir, SETTINGS_FILE).writeBytes(bytes)
                written = true
            }
        }
        return written
    }

    // ------------------------------------------------------------------
    // SystemUI 进程：只读文件
    // ------------------------------------------------------------------

    fun decode(text: String): Settings {
        val map = HashMap<String, String>()
        // 去掉 UTF-8 BOM：Windows 上的编辑器 / PowerShell 写文件会带 BOM，
        // 不去掉的话第一行会变成 "\uFEFFenabled"，这一项就被静默丢了（实测踩到）。
        for (raw in text.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
            val i = line.indexOf('=')
            if (i <= 0 || line.startsWith("#")) continue
            map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        return Settings(
            enabled = map[KEY_ENABLED]?.let { it == "true" || it == "1" } ?: false,
            style = map[KEY_STYLE]?.toIntOrNull() ?: STYLE_GLASS,
            showBattery = map[KEY_SHOW_BATTERY]?.let { it == "true" || it == "1" } ?: true,
            showDate = map[KEY_SHOW_DATE]?.let { it == "true" || it == "1" } ?: true,
        )
    }

    /** 读一次快照；返回 null 表示还没写过（此时用默认值） */
    fun loadFromDisk(): Settings? {
        for (rel in CANDIDATE_DIRS) {
            val f = File("/sdcard/$rel", SETTINGS_FILE)
            if (!f.exists()) continue
            return runCatching { decode(f.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
        }
        return null
    }

    /** 快照的 mtime 签名：变了才重读，避免每秒读文件 */
    fun diskSignature(): Long {
        var newest = 0L
        for (rel in CANDIDATE_DIRS) {
            val f = File("/sdcard/$rel", SETTINGS_FILE)
            if (f.exists()) newest = maxOf(newest, f.lastModified())
        }
        return newest
    }
}
