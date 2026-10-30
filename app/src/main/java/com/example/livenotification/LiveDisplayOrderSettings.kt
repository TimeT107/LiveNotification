package com.example.livenotification

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification

/**
 * 「实时通知显示顺序」——在渠道提醒强度（LivePrioritySettings）之上的一层。
 *
 * ============ 解决什么问题 ============
 * 多个实时通知可能同时活跃（火车行程挂着、外卖也到了、快递也来了），
 * 锁屏上 chip 数量有限、小岛（板块G）一次也只能显示一个 ——
 * 这层设置决定"最优先显示的是哪一个"。
 *
 * ============ 生效方式（app 侧，无 hook） ============
 * 发布任何实时通知之前先查 [shouldPost]：遍历顺序表中排在它前面的组，
 * 只要有任何一组还有活跃通知（ongoing 挂着），这条就**暂不发布**。
 * 高优先组的通知被撤回/完成后，低优先组会在**下一次数据刷新时**自动补位
 * （导航/外卖是秒级刷新，行程是分钟级倒计时刷新，无需额外回落逻辑）。
 *
 * 顺序配置同时写入 prefs；板块G 的小岛轮播会读同一份顺序。
 *
 * ============ 组与通知 id 的映射 ============
 *  - trip    火车(1001) / 航班(1011)
 *  - express 快递(1002)
 *  - nav     导航(1101) / 打车(1102) / 外卖(1103)
 *  音乐(1003/9999)不参与此排序 —— 它由媒体会话独立驱动。
 */
object LiveDisplayOrderSettings {

    const val GROUP_TRIP = "trip"
    const val GROUP_EXPRESS = "express"
    const val GROUP_NAV = "nav"
    const val GROUP_RIDE = "ride"
    const val GROUP_FOOD = "food"

    /** 全部组（含未在默认顺序中的），供 UI 展示 */
    val ALL_GROUPS = listOf(GROUP_TRIP, GROUP_NAV, GROUP_RIDE, GROUP_FOOD, GROUP_EXPRESS)

    private const val PREFS = "live_display_order"
    private const val KEY_ORDER = "order"

    private val DEFAULT_ORDER = listOf(GROUP_TRIP, GROUP_NAV, GROUP_RIDE, GROUP_FOOD, GROUP_EXPRESS)

    fun readOrder(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ORDER, null) ?: return DEFAULT_ORDER
        val parsed = raw.split(",").filter { it in ALL_GROUPS }.distinct()
        // 配置里漏掉的组按默认顺序补到末尾（新增组不丢）
        return parsed + DEFAULT_ORDER.filter { it !in parsed }
    }

    fun writeOrder(context: Context, order: List<String>) {
        val clean = order.filter { it in ALL_GROUPS }.distinct() +
                DEFAULT_ORDER.filter { it !in order }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ORDER, clean.joinToString(",")).apply()
    }

    fun groupLabel(group: String): String = when (group) {
        GROUP_TRIP -> "行程（火车 / 航班）"
        GROUP_EXPRESS -> "快递取件"
        GROUP_NAV -> "导航"
        GROUP_RIDE -> "打车"
        GROUP_FOOD -> "外卖"
        else -> group
    }

    // ============================================================
    // 生效判定
    // ============================================================

    /** 通知 id → 显示组；不在映射里的（音乐等）返回 null */
    private fun groupOfNotificationId(id: Int): String? = when (id) {
        1001, 1011 -> GROUP_TRIP
        1002 -> GROUP_EXPRESS
        1101 -> GROUP_NAV
        1102 -> GROUP_RIDE
        1103 -> GROUP_FOOD
        else -> null
    }

    /**
     * 这条通知现在能不能发（发布前调用）。
     * 顺序表中任何排在前面的组有活跃通知 → false（让位）。
     * 不在顺序表里的组（未配置）默认放行。
     */
    fun shouldPost(context: Context, group: String): Boolean {
        val order = readOrder(context)
        val myIdx = order.indexOf(group)
        if (myIdx <= 0) return true
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
            ?: return true
        val activeGroups = nm.activeNotifications
            .mapNotNull { groupOfNotificationId(it.id) }
            .toSet()
        for (i in 0 until myIdx) {
            if (order[i] in activeGroups) return false
        }
        return true
    }

    /** 便捷包装：shouldPost 才执行 post，返回是否真的发了 */
    inline fun postIfTop(context: Context, group: String, post: () -> Unit): Boolean {
        return if (shouldPost(context, group)) {
            try {
                post()
            } catch (_: Throwable) {
                false
            }
            true
        } else {
            false
        }
    }
}
