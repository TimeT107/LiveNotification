package com.example.livenotification

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 板块H：把高德/滴滴/美团等应用发来的导航·打车·外卖通知，
 * 转成我们自己的 **promoted 实时通知**（锁屏 chip + 展开自绘卡）。
 *
 * ============ 与行程通知（LiveNotificationManager）的关系 ============
 * 同一套机制：`setRequestPromotedOngoing(true)` + `setShortCriticalText(chip)`
 * 让系统在锁屏渲染 chip；`ChipCardExtras.attach` 把展开卡三段式内容塞进 extras，
 * 由 SystemUI 侧的 ChipReplaceHook / ChipCardViews 自绘。
 * 区别只在数据源：行程是用户手填的，这里是实时监听第三方应用得到的。
 *
 * ============ 生命周期 ============
 * 数据源通知（高德自己的通知）被用户划掉或应用撤回时，跟着撤回
 * （见 MusicNotificationListener.onNotificationRemoved）。
 * 同一条通知内容更新时用同一 id 覆盖（notify 会 in-place 更新，不弹新的）。
 */
object NavigationLiveManager {

    private const val CHANNEL_ID = "nav_live"

    /** 每类一张卡：导航 / 打车 / 外卖 */
    private const val NOTIFICATION_ID_NAV = 1101
    private const val NOTIFICATION_ID_RIDE = 1102
    private const val NOTIFICATION_ID_FOOD = 1103

    /** 去重：同内容不重发（高德导航每 2~3 秒刷新一次文本） */
    private val lastHash = HashMap<Int, Int>()

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    /**
     * 渠道重要性走「自定义实时通知优先级」设置（管理页可改）。
     * 改完调 [applyPriority] 重建渠道即可，下一条通知自动按新优先级发出。
     */
    fun createChannel(context: Context) {
        val importance = LivePrioritySettings.readImportance(context, LivePrioritySettings.GROUP_NAV)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "导航 · 打车 · 外卖",
            importance
        ).apply {
            description = "高德地图等应用的实时出行信息"
            setSound(null, null)
            enableVibration(false)
        }
        manager(context).createNotificationChannel(channel)
    }

    /** 优先级设置变更后调用：重建渠道，下次刷新即生效 */
    fun applyPriority(context: Context) {
        createChannel(context)
    }

    fun cancel(context: Context, type: Int) {
        val id = when (type) {
            NavigationNotificationHandler.TYPE_RIDE -> NOTIFICATION_ID_RIDE
            NavigationNotificationHandler.TYPE_FOOD -> NOTIFICATION_ID_FOOD
            else -> NOTIFICATION_ID_NAV
        }
        lastHash.remove(id)
        manager(context).cancel(id)
    }

    fun cancelAll(context: Context) {
        manager(context).cancel(NOTIFICATION_ID_NAV)
        manager(context).cancel(NOTIFICATION_ID_RIDE)
        manager(context).cancel(NOTIFICATION_ID_FOOD)
        lastHash.clear()
    }

    // ============================================================
    // chip 短文本：锁屏胶囊里那几个字
    // ============================================================

    /**
     * chip 短文本对齐高德横幅：「91m 右转」「1.2km 靠左」——距离 + 转向动作。
     * 没有量化信息就退到分钟数，再退到类型词。
     */
    private fun chipText(type: Int, d: NavigationNotificationHandler.NavigationData): String {
        val dist = d.remainingMeters?.let { m ->
            if (m >= 1000) {
                val km = m / 1000.0
                if (km >= 10) "${km.toInt()}km" else String.format("%.1fkm", km)
            } else {
                "${m}m"
            }
        }
        val turn = d.turnAction
        if (dist != null && turn != null) return "$dist $turn"
        if (dist != null) return dist
        if (turn != null) return turn
        d.remainingMinutes?.let { return "${it}min" }
        return when (type) {
            NavigationNotificationHandler.TYPE_RIDE -> "打车"
            NavigationNotificationHandler.TYPE_FOOD -> "外卖"
            // 高德常驻通知只有「正在为您步行导航」这类模板，能拿到出行方式
            // 就显示"步行/骑行/驾车"，比干巴巴的"导航"有信息量
            else -> d.mode ?: "导航"
        }
    }

    // ============================================================
    // 发送
    // ============================================================

    @SuppressLint("NewApi")
    fun show(context: Context, d: NavigationNotificationHandler.NavigationData) {
        val type = d.type
        val notificationId = when (type) {
            NavigationNotificationHandler.TYPE_RIDE -> NOTIFICATION_ID_RIDE
            NavigationNotificationHandler.TYPE_FOOD -> NOTIFICATION_ID_FOOD
            else -> NOTIFICATION_ID_NAV
        }

        // ============ 去重 ============
        // 必须把转向/路名/距离都算进指纹：高德常驻通知的正文永远是同一句模板，
        // 只按 title|text 去重的话，路口变了（「91米右转」→「200米左转」）也不会重发，
        // 卡片就永远停在第一条上。
        val hash = listOf(
            d.title, d.text, d.turnAction, d.roadName, d.mode,
            d.remainingMeters, d.remainingMinutes
        ).joinToString("|").hashCode()
        if (lastHash[notificationId] == hash) return
        lastHash[notificationId] = hash

        createChannel(context)
        val nm = manager(context)

        // ============ Intent：点开回主界面 ============
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // ============ 文案只算一次，三处共用（2026-10-30 用户反馈）============
        //
        // 用户原话："导航实时通知在我们自己软件的首页卡片看是对的，为什么我们
        // 提供给系统的实时通知里面的内容又是不一样的"。
        //
        // 原因是这里原本各写各的：setContentText 用 `d.text`（高德横幅原文，
        // 甚至可能是「正在为您步行导航>>」这类模板），而 chip 卡片用
        // buildSpec 规整过的 core/line2。同一份数据渲染出两套文案，
        // 用户自然觉得通知里是"另一条"。
        //
        // 现在先算出唯一的 spec，通知标题/正文/副标题/自绘卡全部取它。
        val spec = buildSpec(type, d)

        val builder = Notification.Builder(context, CHANNEL_ID)
        builder
            // ============ 芯片图标 = 转向箭头（2026-10-30 用户要求）============
            //
            // 用户："导航时的 chip 图标应该显示应该显示的箭头和多少米"。
            // 芯片的图标位就是通知的 smallIcon，以前这里是 ic_noise（一个和导航
            // 无关的噪音图标）。现在按转向文字自绘箭头（左/右/直行/掉头/环岛/到达），
            // 距离交给芯片文字（chipText 里已经是「80m 右转」）。
            .setSmallIcon(
                if (type == NavigationNotificationHandler.TYPE_NAVIGATION) {
                    Icon.createWithBitmap(TurnGlyph.bitmap(d.turnAction, 96))
                } else {
                    Icon.createWithResource(context, R.drawable.ic_noise)
                }
            )
            .setContentTitle(listOf(spec.lead, spec.leadSub).filter { it.isNotBlank() }
                .joinToString(" · "))
            .setContentText(notificationText(type, d, spec))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(d.at)
            .setShowWhen(true)

        // 副标题放路名（「进入立冬路」），与首页卡片副行完全一致。
        // 打车/外卖不用它 —— 那边的 d.text 才是新信息（司机/餐品）。
        if (type == NavigationNotificationHandler.TYPE_NAVIGATION) {
            spec.line2.takeIf { it.isNotBlank() }?.let { builder.setSubText(it) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setStyle(buildProgressStyle(context, type, d))
            // ★ 高德通知里抓到的转向箭头直接当大图标（展开卡上可见）
            d.icon?.let { builder.setLargeIcon(Icon.createWithBitmap(it)) }
            // ⚠ 导航 chip **不套用**字数上限：它本身就是「80m 右转」这种
            // 极短串，硬截断会把距离截掉一半（"112m 右转" → "112m 右…"），
            // 用户要的"多少米"就没了。字数上限只作用于音乐这类长标题。
            enablePromotedOngoing(builder, chipText(type, d))
            ChipCardExtras.attach(builder, spec)
        } else {
            builder.setStyle(
                Notification.BigTextStyle()
                    .bigText("${d.title}\n${d.text}")
            )
            d.progress.takeIf { it >= 0 }?.let { builder.setProgress(100, it, false) }
        }

        // ★ 显示顺序层：更高优先级的实时通知（行程等）活跃时让位不发，
        // 高优组撤回后本条在下一次数据刷新（秒级）自动补位。
        val group = when (type) {
            NavigationNotificationHandler.TYPE_RIDE -> LiveDisplayOrderSettings.GROUP_RIDE
            NavigationNotificationHandler.TYPE_FOOD -> LiveDisplayOrderSettings.GROUP_FOOD
            else -> LiveDisplayOrderSettings.GROUP_NAV
        }
        if (!LiveDisplayOrderSettings.shouldPost(context, group)) {
            // 让位：本条不发。注意不记 hash（下次刷新同内容也要重新评估）
            lastHash.remove(notificationId)
            return
        }

        nm.notify(notificationId, builder.build())
    }

    /**
     * 通知正文 —— 与首页卡片同一个来源（[buildSpec] 的 core）。
     *
     * 导航类直接复用 core（「沿立冬路直行」），保证"软件里看到的"和
     * "系统通知里写的"是同一句话。
     *
     * 打车/外卖例外：那里 d.text 是「司机已到达」「骑手已取餐」这种
     * 随时会变的实时信息，core 只是概括，丢掉它会少信息。
     */
    private fun notificationText(
        type: Int,
        d: NavigationNotificationHandler.NavigationData,
        spec: ChipCardSpec
    ): String {
        val core = spec.core.ifBlank { d.title }
        return if (type == NavigationNotificationHandler.TYPE_NAVIGATION) core
        else d.text.ifBlank { core }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun enablePromotedOngoing(builder: Notification.Builder, chip: String) {
        builder.setRequestPromotedOngoing(true)
        builder.setShortCriticalText(chip)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildProgressStyle(
        context: Context,
        type: Int,
        d: NavigationNotificationHandler.NavigationData
    ): Notification.ProgressStyle {
        val completedColor = context.getColor(R.color.progress_completed)
        val remainingColor = context.getColor(R.color.progress_remaining)
        // ★ 抓到高德的转向箭头位图 → 直接当进度追踪图标
        val tracker = d.icon?.let { Icon.createWithBitmap(it) } ?: when (type) {
            NavigationNotificationHandler.TYPE_RIDE ->
                Icon.createWithResource(context, android.R.drawable.ic_menu_directions)
            NavigationNotificationHandler.TYPE_FOOD ->
                Icon.createWithResource(context, android.R.drawable.ic_menu_myplaces)
            else ->
                Icon.createWithResource(context, android.R.drawable.ic_menu_compass)
        }

        val style = Notification.ProgressStyle()
            .setStyledByProgress(false)
            .setProgressTrackerIcon(tracker)

        val p = d.progress
        return if (p in 0..100) {
            style
                .setProgress(p)
                .setProgressSegments(
                    listOf(
                        Notification.ProgressStyle.Segment(p).setColor(completedColor),
                        Notification.ProgressStyle.Segment(100 - p).setColor(remainingColor)
                    )
                )
        } else {
            // 没有量化进度：给一条满格纯色细条（视觉占位，不误导）
            style.setProgress(100).setProgressSegments(
                listOf(Notification.ProgressStyle.Segment(100).setColor(remainingColor))
            )
        }
    }

    // ============================================================
    // 展开卡三段式
    // ============================================================

    private fun buildSpec(
        type: Int,
        d: NavigationNotificationHandler.NavigationData
    ): ChipCardSpec {
        val accent = when (type) {
            NavigationNotificationHandler.TYPE_RIDE -> 0xFF2E9E5B.toInt() // 打车绿
            NavigationNotificationHandler.TYPE_FOOD -> 0xFFE0892F.toInt() // 外卖橙
            else -> 0xFF2F7BD6.toInt()                                    // 导航蓝
        }
        val timeLabel = d.remainingMeters?.let {
            if (it >= 1000) "${"%.1f".format(it / 1000.0)}km" else "${it}m"
        } ?: d.remainingMinutes?.let { "$it 分钟" } ?: ""

        // ★ 对齐高德黑色横幅的结构：
        //   core  = 「91米后右转」（距离 + 转向动作）
        //   line2 = 「进入立秋路」（转向后的路名）
        // 解析失败退回原始 title/text。
        val distLabel = d.remainingMeters?.let {
            if (it >= 1000) "${"%.0f".format(it / 1000.0)}公里" else "${it}米"
        }
        // 「沿立冬路直行 112米」是高德横幅的另一种句式：路名在动作**前面**。
        // 这种直接沿用原文（去掉距离，距离放到右侧 time），比硬拼成
        // 「112米后直行 / 进入立冬路」准确 —— 人家本来就是"沿"这条路走，
        // 不是"进入"一条新路。
        val alongText = if (d.text.startsWith("沿")) {
            d.text.replace(Regex("\\d+(?:\\.\\d+)?\\s*(?:米|公里|km|千米)"), "").trim()
        } else null
        val coreText = when {
            alongText != null && alongText.length in 3..24 -> alongText
            distLabel != null && d.turnAction != null -> "${distLabel}后${d.turnAction}"
            d.turnAction != null -> d.turnAction
            d.mode != null -> "${d.mode}导航中"
            else -> d.title.ifBlank { NavigationNotificationHandler.typeLabel(type) }
        }
        // 高德常驻通知的正文是「正在为您步行导航>>」这类模板，清洗成短句再用，
        // 避免和 core 的「步行导航中」重复啰嗦。
        val cleanedText = d.text
            .replace("正在为您", "")
            .replace(">>", "")
            .trim()
        // 导航卡：副行只放路名（「进入立冬路」就是高德横幅的第二行）。
        // 没有路名时宁可留空 —— 否则 text 里的「直行 62米」和主行
        // 「62米后直行」是同一句话的两种语序，摆两遍纯属重复。
        // 打车/外卖卡不受影响，那里 text 是真正的新信息（司机/餐品）。
        val rawLine2 = when {
            alongText != null -> ""   // 路名已经在主行里了
            d.roadName != null -> {
                // 「沿X路」和「进入X路」是两种不同的指引，别一律写成"进入"
                val prefix = if (d.text.contains("沿${d.roadName}")) "沿" else "进入"
                "$prefix${d.roadName}"
            }
            type == NavigationNotificationHandler.TYPE_NAVIGATION -> ""
            else -> cleanedText
        }
        // 用户截图反馈：卡片主行「步行导航中」、副行也是「步行导航中」，重复一遍很难看。
        // 两者互相包含（「步行导航中」vs「步行导航」）就认为无新增信息，副行留空。
        val line2Text = when {
            rawLine2.isBlank() -> ""
            rawLine2 == coreText -> ""
            rawLine2.contains(coreText) || coreText.contains(rawLine2) -> ""
            else -> rawLine2
        }

        // ============ 距离只出现一次（2026-10-30 用户反馈）============
        //
        // 用户看到锁屏岛写成「111米后直行 · 111m」，主行已经带距离，右侧又贴一遍。
        // core 里含距离时把 time 清空；只有「沿立冬路直行」这种
        // 距离被剥离出去的句式才需要右侧补一个「112m」。
        val coreHasDistance = Regex("\\d+(?:\\.\\d+)?\\s*(?:米|公里|千米|km|m\\b)")
            .containsMatchIn(coreText)

        return ChipCardSpec(
            lead = d.appName,
            leadSub = d.mode?.let { "${it}导航" }
                ?: NavigationNotificationHandler.typeLabel(type),
            time = if (type == NavigationNotificationHandler.TYPE_NAVIGATION && coreHasDistance) ""
            else timeLabel,
            core = coreText,
            line2 = line2Text,
            // 导航卡不再放脚注：脚注原本填的就是 core 本身，展开后
            // 大字「沿立冬路直行」下面又跟一行一模一样的灰字，纯属重复；
            // 右侧脚注也和顶部 time（112m）重了。对齐高德黑色横幅的效果就是
            // 一行指令 + 一行路名，剩下的交给顶部那行。
            footLeft = if (type == NavigationNotificationHandler.TYPE_NAVIGATION) "" else coreText,
            footRight = if (type == NavigationNotificationHandler.TYPE_NAVIGATION) "" else timeLabel,
            progress = d.progress,
            accent = accent,
            center = ChipCenterStyle.TEXT,
            trailing = if (d.progress in 0..100) ChipTrailingStyle.PROGRESS
            else ChipTrailingStyle.TEXTS,
        )
    }
}
