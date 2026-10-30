package com.example.livenotification

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 板块H：高德/国产应用导航·打车·外卖实时通知接入。
 *
 * ============ 链路 ============
 * 第三方应用通知 → [handle] 识别+分类+量化解析（剩余距离/分钟）→
 * ① [NavigationStore]（首页「实时出行」卡片，500ms 轮询）
 * ② [NavigationLiveManager]（promoted 实时通知 → 锁屏 chip + 展开自绘卡）
 *
 * ============ 文本格式 ============
 * 各家没有公开规范、版本间差异大，这里按关键词+正则提取**结构化量化信息**：
 *  - 剩余距离：`800米` / `1.2公里` / `500m` / `3km`
 *  - 剩余时间：`3分钟` / `12分` / `5min`
 * 有其中一个就能算 progress（导航场景按剩余/总里程的常见区间估算不可靠，
 * 所以 progress 只在有总量的场景给，否则芯片/卡上只显示 remaining 文本）。
 * 样本驱动迭代：真机日志 tag=NavigationNotif 可看到原始文本，按样本补规则。
 */
object NavigationNotificationHandler {

    private const val TAG = "NavigationNotif"

    /** 目标应用包名 → 展示名 */
    val TARGET_APPS: Map<String, String> = mapOf(
        "com.autonavi.minimap" to "高德地图",
        "com.baidu.BaiduMap" to "百度地图",
        "com.tencent.map" to "腾讯地图",
        "com.sdu.didi.psnger" to "滴滴出行",
        "com.sankuai.meituan" to "美团",
        "me.ele" to "饿了么"
    )

    const val TYPE_NAVIGATION = 0
    const val TYPE_RIDE = 1
    const val TYPE_FOOD = 2

    /** hook 回传的转向信息有效期：超过这个时间没新样本就认为已过期（路口过了） */
    private const val BRIDGE_TTL_MS = 120_000L

    /**
     * 分片合并窗口。
     *
     * 高德横幅被拆成多个 AJX 控件，同一个路口会先后回传
     * 「沿立冬路直行113米」（完整）和「直行」（单个 Label 分片）两条。
     * 窗口内后到的分片只补空缺、不清空已有字段。
     * 取 20s：探针每 8s 心跳重发一次，窗口内 prev 一定新鲜；
     * 太小（原来 5s）会让分片把距离抹掉，卡片闪一下没距离的状态。
     */
    private const val BRIDGE_MERGE_MS = 20_000L

    /** 关键词分类表（粗分类，真机样本到位后再细化） */
    private val NAV_KEYWORDS = listOf(
        "导航", "已驶入", "前方", "红绿灯", "左转", "右转", "掉头",
        "预计", "公里", "到达目的地", "路况", "偏航", "进入"
    )
    private val RIDE_KEYWORDS = listOf(
        "司机", "车牌", "行程", "接驾", "上车", "已到达", "订单", "等待乘客"
    )
    private val FOOD_KEYWORDS = listOf(
        "骑手", "配送", "取餐", "商家", "外卖", "即将送达", "已下单", "配送员"
    )

    data class NavigationData(
        val packageName: String,
        val appName: String,
        val type: Int,
        val title: String,
        val text: String,
        val at: Long,
        /** 剩余距离（米）。解析失败为 null */
        val remainingMeters: Int? = null,
        /** 剩余时间（分钟）。解析失败为 null */
        val remainingMinutes: Int? = null,
        /** 0..100；未知为 -1（通知上不画比例进度条） */
        val progress: Int = -1,
        /** 转向动作（右转/左转/掉头/直行/靠左…）。解析失败为 null */
        val turnAction: String? = null,
        /** 转向后的路名（「进入立秋路」→ 立秋路）。解析失败为 null */
        val roadName: String? = null,
        /** 从数据源通知里抓到的转向箭头/场景图标（largeIcon 或自定义布局内嵌图） */
        val icon: android.graphics.Bitmap? = null,
        /** 出行方式（步行/骑行/驾车/公交）。解析失败为 null */
        val mode: String? = null,
        /**
         * 是否由「高德进程 hook」回传（true）而不是通知解析出来（false）。
         *
         * 高德的常驻导航通知每几秒就可能刷新一次，而刷新出来的通知里
         * **永远没有转向信息** —— 如果不管，它会把 hook 抓到的
         * 「91米后右转 / 进入立秋路」覆盖回「步行导航中」。
         * 所以 hook 数据带 [bridgeAt] 时间戳，通知刷新时向内**补齐**而不是覆盖。
         */
        val fromBridge: Boolean = false,
        /** hook 数据到达时间（0 = 非 hook 数据） */
        val bridgeAt: Long = 0L
    )

    fun handle(context: Context, sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        // 过滤自己的通知，避免自监听
        if (pkg == context.packageName) return
        val appName = TARGET_APPS[pkg] ?: return

        try {
            val extras = sbn.notification.extras
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = listOf(
                extras.getCharSequence(Notification.EXTRA_TEXT),
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
                extras.getCharSequence(Notification.EXTRA_SUB_TEXT),
                extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
            ).filterNotNull().joinToString(" ") { it.toString() }.trim()

            // ★ RemoteViews 深度取文本：高德等应用常用自定义通知布局，
            // 标准 extras 里可能是空的或只有 App 名。把 contentView 真实
            // inflate 出来遍历 TextView，拿到横幅同源的导航文本。
            val deep = deepText(context, sbn)
            val mergedText = listOf(text, deep.orEmpty())
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" ")
                .trim()

            if (title.isBlank() && mergedText.isBlank()) return

            val type = classify(title, mergedText)
            val full = "$title $mergedText"
            val icon = extractIcon(context, sbn)

            val data = NavigationData(
                packageName = pkg,
                appName = appName,
                type = type,
                title = title,
                text = text.ifBlank { deep ?: "" },
                at = sbn.postTime,
                remainingMeters = parseMeters(full),
                remainingMinutes = parseMinutes(full),
                progress = parseProgress(full),
                turnAction = parseTurnAction(full),
                roadName = parseRoadName(full),
                icon = icon,
                mode = parseMode(full)
            )

            // ★ hook 数据保护：高德的常驻通知每次刷新都只有模板文案
            // （「高德地图持续为您导航」/「正在为您步行导航>>」），**没有转向**。
            // 如果直接 put + show，就会把 hook 抓到的转向信息冲掉 ——
            // 这正是「明明 hook 到了，卡片却还是显示『步行导航中』」的原因之一。
            // 规则：最近 2 分钟内 hook 给过转向/路名，就用它补齐空缺字段。
            val prev = NavigationStore.get(pkg)
            val merged = if (
                prev != null && prev.fromBridge &&
                System.currentTimeMillis() - prev.bridgeAt < BRIDGE_TTL_MS
            ) {
                data.copy(
                    turnAction = data.turnAction ?: prev.turnAction,
                    roadName = data.roadName ?: prev.roadName,
                    remainingMeters = data.remainingMeters ?: prev.remainingMeters,
                    mode = data.mode ?: prev.mode,
                    icon = data.icon ?: prev.icon,
                    fromBridge = true,
                    bridgeAt = prev.bridgeAt
                )
            } else data

            NavigationStore.put(merged)

            // ★ 转成我们自己的 promoted 实时通知（锁屏 chip）
            NavigationLiveManager.show(context, merged)

            Log.d(
                TAG, "命中目标应用[$appName] type=${typeLabel(type)} " +
                    "rem=${data.remainingMeters}min=${data.remainingMinutes} " +
                    "turn=${data.turnAction} road=${data.roadName} icon=${icon != null} " +
                    "title=\"$title\" text=\"${mergedText.take(80)}\""
            )
        } catch (t: Throwable) {
            Log.w(TAG, "解析目标应用通知失败: ${t.message}")
        }
    }

    // ============================================================
    // 量化解析
    // ============================================================

    /**
     * 转向动作解析（取**最后一个**匹配 —— 导航文本里最新的指令在最后）。
     * 覆盖高德/百度常用话术：左前方/右前方转弯、掉头、靠左、直行、环岛等。
     */
    private val TURN_REGEX = Regex(
        "(左前方|右前方|左后方|右后方|向左|向右|左转|右转|掉头|直行|靠左|靠右|" +
                "进入环岛|驶离环岛|左转后|右转后)"
    )
    private fun parseTurnAction(full: String): String? =
        TURN_REGEX.findAll(full).lastOrNull()?.groupValues?.get(1)

    /**
     * 路名解析：「进入立秋路」「驶入京港澳高速」「沿兴龙大道」→ 抓后面那个
     * 以 路/街/道/大道/巷/桥/高速/匝道/辅路 结尾的词。
     */
    private val ROAD_REGEX = Regex(
        "(?:进入|驶入|沿|汇入)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{2,16}?" +
                "(?:路|街|道|大道|巷|桥|高速|匝道|辅路))"
    )
    private fun parseRoadName(full: String): String? =
        ROAD_REGEX.findAll(full).lastOrNull()?.groupValues?.get(1)

    /**
     * 出行方式。高德的常驻导航通知正文就是
     * 「正在为您步行导航>>」「正在为您骑行导航>>」这类模板
     * （见 APK 资源 string/notification_content_foot_navi 等），
     * 这是通知里**唯一**能拿到的有效信息，用来把 chip 从干巴巴的"导航"
     * 变成"步行""骑行""驾车"。
     */
    private fun parseMode(full: String): String? = when {
        full.contains("步行") -> "步行"
        full.contains("骑行") -> "骑行"
        full.contains("驾车") || full.contains("开车") -> "驾车"
        full.contains("公交") || full.contains("地铁") -> "公交"
        else -> null
    }

    // ============================================================
    // 通知内容深度提取（自定义布局 / 内嵌图标）
    // ============================================================

    /**
     * 把数据源通知的 contentView 真实 inflate 出来，遍历收集所有文本。
     * 高德的自定义通知布局里才有「91米后右转 进入立秋路」这种横幅同源内容，
     * 标准 extras 可能拿不到。本进程内 apply 远端布局，任何异常都吞掉。
     */
    private fun deepText(context: Context, sbn: StatusBarNotification): String? = runCatching {
        val rb = Notification.Builder.recoverBuilder(context, sbn.notification)
        for (factory in listOf({ rb.createContentView() }, { rb.createBigContentView() })) {
            val views = runCatching { factory() }.getOrNull() ?: continue
            val vg = android.widget.LinearLayout(context)
            runCatching { views.apply(context, vg) }.getOrNull() ?: continue
            val sb = StringBuilder()
            fun walk(v: android.view.View) {
                if (sb.length > 240) return
                if (v is android.widget.TextView) {
                    v.text?.toString()?.takeIf { it.isNotBlank() }?.let {
                        sb.append(it).append(' ')
                    }
                }
                (v as? android.view.ViewGroup)?.let {
                    for (i in 0 until it.childCount) walk(it.getChildAt(i))
                }
            }
            walk(vg)
            val out = sb.toString().trim()
            if (out.isNotBlank()) return@runCatching out
        }
        null
    }.getOrNull()

    /**
     * 抓转向箭头图标：优先自定义布局里的 ImageView 位图（高德的黑色横幅箭头
     * 就是这么内嵌在通知里的），退到通知 largeIcon。
     */
    private fun extractIcon(
        context: Context,
        sbn: StatusBarNotification
    ): android.graphics.Bitmap? = runCatching {
        // ① 自定义布局里的 ImageView（取最后一张小尺寸位图，通常就是箭头）
        var found: android.graphics.Bitmap? = null
        val rb = Notification.Builder.recoverBuilder(context, sbn.notification)
        for (factory in listOf({ rb.createContentView() }, { rb.createBigContentView() })) {
            val views = runCatching { factory() }.getOrNull() ?: continue
            val vg = android.widget.LinearLayout(context)
            runCatching { views.apply(context, vg) }.getOrNull() ?: continue
            fun walk(v: android.view.View) {
                if (v is android.widget.ImageView) {
                    val d = v.drawable
                    val bm = (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    if (bm != null && bm.width <= 256 && bm.height <= 256) found = bm
                }
                (v as? android.view.ViewGroup)?.let {
                    for (i in 0 until it.childCount) walk(it.getChildAt(i))
                }
            }
            walk(vg)
            if (found != null) return@runCatching found
        }
        // ② 通知 largeIcon（注意：Kotlin 的 n.largeIcon 会命中废弃的 Bitmap 字段，
        //    必须显式调 getLargeIcon() 拿 android.graphics.drawable.Icon）
        val large = runCatching {
            sbn.notification.getLargeIcon()?.loadDrawable(context)
        }.getOrNull()
        (large as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: found
    }.getOrNull()

    /** `800米` / `500m` / `1.2公里` / `3km` → 米（取最后一个匹配，导航文本里后者更新） */
    private fun parseMeters(full: String): Int? {
        val km = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:公里|km|千米)")
            .findAll(full).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
        if (km != null) return (km * 1000).toInt()

        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:米|m)")
            .findAll(full).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
        return m?.toInt()
    }

    /** `3分钟` / `12分` / `5min` → 分钟（取最后一个匹配） */
    private fun parseMinutes(full: String): Int? {
        return Regex("(\\d+)\\s*(?:分钟|分(?!钟)|min)")
            .findAll(full).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * 「预计 HH:MM 到达/送达」→ 按出发时刻到现在估算进度。
     * 只有 ETA 文本时：progress = 已耗时/总时长，必须有可靠的起点信息才给，
     * 否则 -1（不画比例条，只显示 remaining 文本）。
     * 简化实现：无起点信息时一律 -1，由 ETA 交给 time 字段展示。
     */
    private fun parseProgress(full: String): Int {
        // 预留：拿到「出发时间 + ETA」样本后补。当前保守返回 -1。
        return -1
    }

    private fun classify(title: String, text: String): Int {
        val full = "$title $text"
        val ride = RIDE_KEYWORDS.count { full.contains(it) }
        val food = FOOD_KEYWORDS.count { full.contains(it) }
        val nav = NAV_KEYWORDS.count { full.contains(it) }
        return when {
            nav >= ride && nav >= food && nav > 0 -> TYPE_NAVIGATION
            food > ride -> TYPE_FOOD
            ride > 0 -> TYPE_RIDE
            else -> TYPE_NAVIGATION
        }
    }

    fun typeLabel(type: Int): String = when (type) {
        TYPE_RIDE -> "打车"
        TYPE_FOOD -> "外卖"
        else -> "导航"
    }

    // ============================================================
    // 来自高德进程 hook 的原始片段（转向指令只在这里有）
    // ============================================================

    /**
     * 高德进程内的 [com.example.livenotification.navihook.NaviBridgeHook] 把命中的
     * JS 载荷/横幅文字广播回来，这里统一解析成 [NavigationData] 并发布。
     *
     * 反向结论：通知里只有常驻模板（「正在为您步行导航>>」），转向指令只能这样拿。
     * 解析要求至少拿到转向动作或路名之一，否则视为地图界面噪音丢弃。
     */
    fun publishFromBridge(context: Context, pkg: String, raw: String): String {
        val appName = TARGET_APPS[pkg] ?: return "未知包名 $pkg"
        val text = cleanPayload(raw)
        if (text.isBlank()) return "空载荷"

        // 轻量探针一次可能给出多条候选（\u0001 分隔）：高德导航页同一时刻
        // 树上挂着「当前指令 78米后右转」和「下一个路口 33米后右转」。
        // 真机实测：整串直接解析时 parseMeters 取最后一个，结果把 78 读成 33，
        // 卡片和横幅对不上。所以先挑出最像"当前指令"的那一条再解析。
        val payload = pickPrimary(raw)

        val turn = parseTurnAction(payload)
        val road = parseRoadName(payload) ?: parseRoadFromJson(raw)
        val meters = parseMeters(payload) ?: parseDistanceFromJson(raw)
        val summary = "turn=${turn ?: "-"} road=${road ?: "-"} m=${meters ?: "-"}"

        if (turn == null && road == null) return "$summary → 丢弃（无转向/路名）"

        // 横幅被高德拆成多个 AJX 控件：除了完整的「沿立冬路直行113米」，
        // 单个 Label 还会单独吐「直行」「米后」这类分片。分片里没有距离，
        // 直接覆盖会把「113m」抹掉再补回来 —— 卡片闪一下没距离的状态。
        // 真机日志（13:19:28）：desc=沿立冬路直行113米 → Label=直行 → 又回到 desc。
        //
        // 规则：
        //   ① 合并窗口 20s（探针每 8s 心跳重发，窗口内 prev 必然是新鲜的）；
        //   ② 只在「还看不出换了指令」时继承旧的距离/路名 ——
        //      分片不带转向词（turn==null）算「看不出」，
        //      带了且和上一条不同（直行 → 右转）就必须把旧距离丢掉，
        //      否则「右转」会挂着上一段的 113m。
        val nowAt = System.currentTimeMillis()
        val prev = NavigationStore.get(pkg)
        val prevFresh = prev != null && prev.fromBridge && nowAt - prev.bridgeAt < BRIDGE_MERGE_MS
        val sameInstruction = prevFresh && (turn == null || turn == prev!!.turnAction)
        val mTurn = turn ?: if (prevFresh) prev!!.turnAction else null
        val mRoad = road ?: if (sameInstruction) prev!!.roadName else null
        val mMeters = meters ?: if (sameInstruction) prev!!.remainingMeters else null

        val data = NavigationData(
            packageName = pkg,
            appName = appName,
            type = TYPE_NAVIGATION,
            title = appName,
            text = payload.take(80),
            at = nowAt,
            remainingMeters = mMeters,
            remainingMinutes = parseMinutes(payload) ?: if (sameInstruction) prev!!.remainingMinutes else null,
            progress = parseProgress(payload),
            turnAction = mTurn,
            roadName = mRoad,
            mode = parseMode(payload) ?: if (sameInstruction) prev!!.mode else null,
            fromBridge = true,
            bridgeAt = nowAt
        )
        NavigationStore.put(data)
        NavigationLiveManager.show(context, data)
        Log.d(
            TAG, "hook 片段解析：turn=$turn road=$road m=$meters " +
                "mode=${data.mode} raw=\"${text.take(60)}\""
        )
        return summary
    }

    /**
     * 从探针的一串候选里挑出「当前指令」那一条。
     *
     * 高德导航页的 View 树里同时存在当前指令和下一个路口的提示；
     * 真机样本：`78米后右转\u000133米后右转`。优先级：
     *   ① 既有距离又有转向动作的（最像横幅主行）
     *   ② 只有转向动作的
     *   ③ 只有路名的（「进入立秋路」）
     *   ④ 第一条
     */
    private val DIST_REGEX = Regex("\\d+(?:\\.\\d+)?\\s*(?:米|公里|km|千米)")

    private fun pickPrimary(raw: String): String {
        if (!raw.contains('\u0001')) return cleanPayload(raw)
        val parts = raw.split('\u0001').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return cleanPayload(raw)
        val picked = parts.firstOrNull {
            DIST_REGEX.containsMatchIn(it) && TURN_REGEX.containsMatchIn(it)
        } ?: parts.firstOrNull { TURN_REGEX.containsMatchIn(it) }
            ?: parts.firstOrNull { ROAD_REGEX.containsMatchIn(it) }
            ?: parts.first()
        return cleanPayload(picked)
    }

    /** 去掉 JSON 引号/转义，便于复用同一套正则 */
    private fun cleanPayload(raw: String): String = raw
        // 轻量探针把屏幕上的多条候选拼成一串（\u0001 分隔）；
        // 换成空格后正好还原成「91米后右转 进入立秋路」这种可解析的句子
        .replace('\u0001', ' ')
        .replace("\\n", " ")
        .replace("\\t", " ")
        .replace("\"", " ")
        .replace("\\\\", " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun parseDistanceFromJson(raw: String): Int? =
        Regex("\"remain_?[dD]istance\"\\s*:\\s*\"?(\\d{1,7})")
            .find(raw)?.groupValues?.get(1)?.toIntOrNull()

    private fun parseRoadFromJson(raw: String): String? =
        Regex("\"(?:next_?[rR]oad_?[nN]ame|nextRoad|roadName)\"\\s*:\\s*\"([^\"]{1,20})\"")
            .find(raw)?.groupValues?.get(1)
}
