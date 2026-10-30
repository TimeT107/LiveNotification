package com.example.livenotification.island.live

import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import com.example.livenotification.ChipCardExtras
import com.example.livenotification.ChipCardSpec

/**
 * 锁屏岛的「实时通知」数据源 —— 让岛直接承载实时通知（板块联动）。
 *
 * ============ 为什么用「读通知」而不是新建跨进程通道 ============
 *
 * 实时通知的正文本来就在我们自己发的通知里：每个 Manager 发通知时都会把
 * 三段式字段写进 `Notification.extras`（`ln.chip.core` / `line2` / `time`…，
 * 见 [ChipCardExtras]）。而岛运行在 SystemUI 进程，本来就遍历得到通知行，
 * 也能通过反射拿到 `StatusBarNotification`（`collectNotifications` 已经这么做）。
 *
 * 所以这里**不需要**广播、不需要模块进程活着、不需要新建配置文件通道：
 * 岛看到的就是用户此刻真能看到的那条通知，天然一致。
 *
 * ============ 分组与排序 ============
 *
 * 分组完全由**通知自己**说明：
 *   · `channelId`：live=行程 / express=快递 / nav_live=导航族 / verification / flashlight
 *   · `sbn.id`：nav_live 渠道下 1102=打车 1103=外卖，其余按导航
 *
 * 排序沿用用户在「实时通知优先级」里排的顺序（[LiveDisplayOrderSettings]），
 * 由配置快照跨进程下发（`live_order` 键），解析见 [parseOrder]。
 */
object LiveFeed {

    const val GROUP_TRIP = "trip"
    const val GROUP_NAV = "nav"
    const val GROUP_RIDE = "ride"
    const val GROUP_FOOD = "food"
    const val GROUP_EXPRESS = "express"
    const val GROUP_VERIFICATION = "verification"
    const val GROUP_FLASHLIGHT = "flashlight"

    /**
     * 兜底顺序。
     *
     * 前五个与 `LiveDisplayOrderSettings.DEFAULT_ORDER` 保持一致；
     * 取件码/手电筒不在那把排序里（它们进来得晚），排在最后 ——
     * 手电筒是"常亮"类通知，一直挂在锁屏上会挡住真正重要的行程信息。
     */
    val DEFAULT_ORDER = listOf(
        GROUP_TRIP, GROUP_NAV, GROUP_RIDE, GROUP_FOOD,
        GROUP_EXPRESS, GROUP_VERIFICATION, GROUP_FLASHLIGHT
    )

    /** 岛要显示的一条实时通知 */
    class Item(
        val group: String,
        val pkg: String,
        val key: String,
        val spec: ChipCardSpec,
        /**
         * 通知自带的小图标。
         *
         * 直接用应用图标（高德/滴滴/美团）而不是自己画一套 glyph：
         * 一来一眼就知道是哪个业务，二来不需要为七种业务各画一条 path
         * （这套 Glyphs 是纯 Path 手绘的，加七个图标的成本和出错面都不划算）。
         */
        val smallIcon: android.graphics.drawable.Icon?,
        /** 承载这条通知的行视图；用于"岛显示了就不在锁屏上重复显示"的压制 */
        val row: View?
    ) {
        /** 内容签名：任一字幕变化都算变了，控制器据此决定是否重绘 */
        val signature: String
            get() = "$group|$pkg|$key|${spec.lead}|${spec.leadSub}|${spec.time}|" +
                "${spec.core}|${spec.line2}|${spec.line3}|${spec.accent}"
    }

    /**
     * 解析跨进程下发的顺序串（`trip,nav,ride,food,express`）。
     *
     * 未知组丢弃、重复保留首个、漏掉的组按 [DEFAULT_ORDER] 补到末尾 ——
     * 这样即使模块版本比 SystemUI 里的旧（新增了组），也不会因为
     * 顺序表里没有它就把这类通知整个丢掉。
     */
    fun parseOrder(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return DEFAULT_ORDER
        val parsed = raw.split(',')
            .map { it.trim() }
            .filter { it in DEFAULT_ORDER }
            .distinct()
        return parsed + DEFAULT_ORDER.filter { it !in parsed }
    }

    /** 通知 → 分组；不是我们的实时通知就返回 null */
    fun groupOf(sbn: StatusBarNotification): String? {
        val channel = sbn.notification?.channelId ?: return null
        return when (channel) {
            "live" -> GROUP_TRIP
            "express" -> GROUP_EXPRESS
            "verification" -> GROUP_VERIFICATION
            "flashlight" -> GROUP_FLASHLIGHT
            // 导航/打车/外卖共用一个渠道，靠通知 id 区分
            "nav_live" -> when (sbn.id) {
                1102 -> GROUP_RIDE
                1103 -> GROUP_FOOD
                else -> GROUP_NAV
            }
            // music_playback_v2 刻意不参与：音乐由媒体会话独立驱动，岛的媒体
            // 形态比这张通知丰富得多（封面/进度/控制键），不能让它顶掉。
            else -> null
        }
    }

    /**
     * 遍历通知栈，采集全部"我们自己发的实时通知"，按 [order] 排好序。
     *
     * @param sbnOf 由调用方提供的反射取 sbn 实现（IslandController 已有，
     *              跨 ROM 的兼容逻辑只在那一处，避免两套实现漂移）
     */
    fun collect(
        stack: View,
        order: List<String>,
        sbnOf: (View) -> StatusBarNotification?,
        maxNodes: Int = 260,
        maxItems: Int = 12
    ): List<Item> {
        val out = ArrayList<Item>(4)
        val seen = HashSet<String>()
        val queue = ArrayDeque<View>()
        queue.addLast(stack)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            if (node is ViewGroup) for (i in 0 until node.childCount) queue.addLast(node.getChildAt(i))
            if (!node.javaClass.simpleName.contains("Row", ignoreCase = true)) continue

            val sbn = runCatching { sbnOf(node) }.getOrNull() ?: continue
            val n = sbn.notification ?: continue
            if (n.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0) continue

            val group = groupOf(sbn) ?: continue
            val spec = runCatching { ChipCardExtras.read(n.extras) }.getOrNull() ?: continue
            // 只有"卡片内容确实有东西"才算，避免只带 exempt 标记的通知混进来
            if (spec.core.isBlank() && spec.lead.isBlank()) continue

            val key = sbn.key ?: (sbn.packageName + '#' + sbn.id)
            if (!seen.add(key)) continue

            out.add(Item(group, sbn.packageName, key, spec, n.smallIcon, node))
            if (out.size >= maxItems) break
        }

        if (out.size <= 1) return out
        // 按用户配置的顺序排；同组内保持遍历顺序（栈里本来就按时间倒序）
        return out.sortedBy { item ->
            val i = order.indexOf(item.group)
            if (i < 0) order.size else i
        }
    }
}
