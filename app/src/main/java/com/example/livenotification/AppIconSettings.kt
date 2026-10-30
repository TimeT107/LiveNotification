package com.example.livenotification

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * 桌面启动图标切换。
 *
 * ============ 为什么是 activity-alias，而不是"运行时换图标" ============
 *
 * Android 的 launcher 图标写在清单里（`android:icon`），是**编译期资源**，
 * 同一个 Activity 在运行时改不了。唯一正规做法：
 * 准备多个 `activity-alias` 指向同一个 MainActivity，每个 alias 一套图标，
 * 同一时刻只启用一个 —— `PackageManager.setComponentEnabledSetting` 生效后
 * 桌面会立即刷新（部分启动器需要几秒）。
 *
 * 清单里已经声明：
 *   · `.LauncherDefault` —— 原图标，默认启用
 *   · `.LauncherMascot`  —— 薯片小人图标，默认禁用
 *
 * ⚠ 必须"先开新的、再关旧的"：反过来的话中间会有一瞬两个 alias 都被禁用，
 *   部分桌面会把图标直接删掉（且不会自己回来）。
 */
object AppIconSettings {

    const val ICON_DEFAULT = 0
    const val ICON_MASCOT = 1

    private const val PREFS = "app_icon"
    private const val KEY_ICON = "icon_kind"

    private const val ALIAS_DEFAULT = ".LauncherDefault"
    private const val ALIAS_MASCOT = ".LauncherMascot"

    fun read(context: Context): Int = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_ICON, ICON_DEFAULT)
    }.getOrDefault(ICON_DEFAULT)

    /**
     * 应用某个图标选择。返回是否成功（失败时静默保留原状，绝不崩）。
     */
    fun apply(context: Context, kind: Int): Boolean = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        val wantMascot = kind == ICON_MASCOT
        val wantName = pkg + if (wantMascot) ALIAS_MASCOT else ALIAS_DEFAULT
        val otherName = pkg + if (wantMascot) ALIAS_DEFAULT else ALIAS_MASCOT

        // 1) 先启用目标（此刻可能两个都启用，桌面会短暂出现两个图标，但不会丢图标）
        pm.setComponentEnabledSetting(
            ComponentName(pkg, wantName),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        // 2) 再禁用另一个
        pm.setComponentEnabledSetting(
            ComponentName(pkg, otherName),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_ICON, if (wantMascot) ICON_MASCOT else ICON_DEFAULT).apply()
        true
    }.getOrDefault(false)

    fun label(kind: Int): String =
        if (kind == ICON_MASCOT) "薯片小人" else "默认"
}
