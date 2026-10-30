package com.example.livenotification

import android.app.NotificationManager
import android.content.Context

/**
 * 「自定义实时通知优先级」设置（管理页）。
 *
 * 我们自己发出的实时通知分三组渠道，重要性各自可调：
 *  - [GROUP_LIVE]  行程实时通知（火车 / 航班，channel "live"）
 *  - [GROUP_NAV]   导航·打车·外卖（channel "nav_live"）
 *  - [GROUP_MUSIC] 音乐播放（channel "music_playback_v2"，一般不用动）
 *
 * 渠道重要性不能原地改（Android 会忽略已有渠道的重要性变更），
 * 所以这里保存的是**期望值**；应用方式是「按新重要性重建同名渠道」。
 * 对已存在的渠道，重建只会影响**之后发出的新通知**——行程和导航通知
 * 都是周期性刷新的（秒级/分钟级），所以用户改完几秒内生效，无需重启。
 *
 * 头等重要的事：promoted（chip）资格与重要性无关，降优先级只影响
 * 是否响铃/悬浮，锁屏 chip 和展开卡照常 —— 用户可以放心调低不打扰自己。
 */
object LivePrioritySettings {

    /** 组 id（渠道组） */
    const val GROUP_LIVE = "live"
    const val GROUP_NAV = "nav_live"
    const val GROUP_MUSIC = "music"

    /** 三档重要性（对齐 NotificationManager.IMPORTANCE_*） */
    const val LEVEL_LOW = NotificationManager.IMPORTANCE_MIN       // 静默，仅通知栏
    const val LEVEL_MID = NotificationManager.IMPORTANCE_DEFAULT   // 无声提示
    const val LEVEL_HIGH = NotificationManager.IMPORTANCE_HIGH     // 悬浮 + 声音（HEADS_UP 由系统定）

    private const val PREFS = "live_priority"

    private val DEFAULTS = mapOf(
        GROUP_LIVE to LEVEL_HIGH,
        GROUP_NAV to LEVEL_HIGH,
        GROUP_MUSIC to LEVEL_LOW,
    )

    fun readImportance(context: Context, group: String): Int {
        val def = DEFAULTS[group] ?: LEVEL_DEFAULT
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(group, def)
    }

    fun writeImportance(context: Context, group: String, importance: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(group, importance).apply()
    }

    /** 把变更落到渠道上：按组重建对应渠道 */
    fun apply(context: Context, group: String) {
        when (group) {
            GROUP_LIVE -> LiveNotificationManager(context).createChannelWith(
                readImportance(context, GROUP_LIVE)
            )
            GROUP_NAV -> NavigationLiveManager.applyPriority(context)
            GROUP_MUSIC -> MusicNotificationManager(context).recreateChannelWith(
                readImportance(context, GROUP_MUSIC)
            )
        }
    }

    private const val LEVEL_DEFAULT = NotificationManager.IMPORTANCE_DEFAULT

    /** 三档的展示名 */
    fun levelName(level: Int): String = when (level) {
        LEVEL_LOW -> "低（静默）"
        LEVEL_MID -> "中（无提示音）"
        else -> "高（悬浮提醒）"
    }

    fun groupLabel(group: String): String = when (group) {
        GROUP_NAV -> "导航 · 打车 · 外卖"
        GROUP_MUSIC -> "音乐播放"
        else -> "行程实时通知"
    }

    fun groupDesc(group: String): String = when (group) {
        GROUP_NAV -> "高德/滴滴/美团等实时出行卡片的提醒强度"
        GROUP_MUSIC -> "音乐卡片的提醒强度（通常保持低即可）"
        else -> "火车/航班行程通知的提醒强度"
    }

    val ALL_GROUPS = listOf(GROUP_LIVE, GROUP_NAV, GROUP_MUSIC)
}
