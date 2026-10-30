package com.example.livenotification.island.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.example.livenotification.island.hook.IslandLogger
import com.example.livenotification.island.media.MediaSnapshot
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Hook ID：`CHIP.VIEW.TEMPLATE_MUTATE`（短名 **CardRestyle**）+ `CHIP.VIEW.ROW_DETECT`
 * （短名 **RowDetect**）— 落点表见 `tools/HOOK_MAP.md` §3.2
 *
 * 本类不自己挂 hook：入口借 `CORE.INFRA.VIEW_ATTACH` 分流，由
 * [com.example.livenotification.island.hook.IslandController.onMaybeChipRow] 调进来。
 * 与 `CHIP.VIEW.CONTENT_REPLACE`（CardSwap）**互斥**——那边一旦开启，
 * 系统模板根会被整体替换，[isChipRow] 认不到 `progress` 模板就会静默失效。
 *
 * 状态栏通知 chip 展开卡的"横向卡片"改造器。
 *
 * ============ 背景（2026-10-28 按 Android 17 / PixelOS 17 实测校正）============
 *
 * 早期版本按 `chip_title / chip_badge / chip_time / chip_progress` 这组 id 找模板，
 * 那是 Android 16 时代 Pixel SystemUI 的旧 chip 版式。**Android 17 已换成 2025 版式**，
 * 这组 id 在 PixelOS 17 的 SystemUI 与 framework-res 资源表里都不存在（实测各 0 条），
 * 于是 `resolveIds()` 恒失败 → [isChipRow] 恒 false → 音乐卡永远不被改造。
 *
 * Android 17 的真实模板在 **framework-res**（不在 SystemUI）：
 *
 *   res/layout/notification_2025_template_promoted_progress.xml
 *   res/layout/notification_2025_template_expanded_progress.xml
 *
 *   FrameLayout id=status_bar_latest_event_content tag="progress"   ← 模板根（靠 tag 认）
 *     └ LinearLayout（垂直，整卡）
 *         ├ FrameLayout（首行）
 *         │   ├ include notification_2025_template_header   id=notification_header
 *         │   ├ LinearLayout id=notification_main_column
 *         │   │   ├ id=title / id=alt_subtext / id=text / id=right_icon
 *         │   └ include notification_2025_right_icon
 *         ├ LinearLayout（进度行）
 *         │   ├ CachingIconView id=notification_progress_start_icon
 *         │   ├ com.android.internal.widget.NotificationProgressBar id=progress
 *         │   └ CachingIconView id=notification_progress_end_icon
 *         └ include notification_2025_action_list
 *
 * 这些 id 都是 **android 包**的公/私有 id，和 ROM 定制无关，所以稳定；
 * 折叠态音乐模板是 `notification_2025_template_collapsed_media`，tag="media"、
 * 根类 `MediaNotificationView`，天然不会被本类命中（改造只作用于展开那条）。
 *
 * ============ 改造内容 ============
 *   · 行背景透明，模板根换成圆角深色卡片（专辑取色压暗）
 *   · 左侧插入专辑封面（FrameLayout 叠放 + 给主列让出 paddingStart）
 *   · 歌名加大加粗、歌手灰字
 *   · 进度行下方插入 [时间行] 与 [收藏|上一首|播放|下一首|输出] 控制行，
 *     按钮接 MediaController 真实控制
 *
 * 模板每次通知更新都会重新 bind，所以 [ensure] 是**幂等**的，由
 * IslandController 的 ticker 周期性重跑；注入的控件用 tag 标记避免重复。
 */
object ChipCardRestyler {

    private const val TAG_CONTROLS = "lnk_chip_controls"
    private const val TAG_ART = "lnk_chip_art"
    private const val TAG_TIMES = "lnk_chip_times"
    private const val TAG_TITLE = "lnk_chip_title"
    private const val TAG_PROGRESS = "lnk_chip_progress"

    /** A17 模板根上 xml 里的 android:tag；折叠态音乐模板是 "media"，不会命中 */
    private const val TEMPLATE_TAG = "progress"

    // ---- framework-res（android 包）id，resolveIds() 里填 ----
    private var titleId = 0        // android:id/title          0x01020016
    private var subtextId = 0      // android:id/alt_subtext    0x0102021f
    private var bodyId = 0         // android:id/text           0x010205a8
    private var rightIconId = 0    // android:id/right_icon     0x0102050a
    private var progressId = 0     // android:id/progress       0x0102000d
    private var mainColumnId = 0   // android:id/notification_main_column  0x01020467
    private var headerId = 0       // android:id/notification_header       0x01020464

    private var idsResolved = false

    // ------------------------------------------------------------------
    // 样式参数（由 IslandController 每次 tick 从配置快照推入）
    //
    // 用户要求「hook 状态芯片的样式长度」两者都要：长度已经落在发通知时
    // （ChipStyleSettings.limit），样式则在这里 —— 展开卡的圆角、标题字号、
    // 底色暗度都做成设置项，改完下一次 tick 就生效，不用重装模块。
    // ------------------------------------------------------------------

    @Volatile
    private var styleCornerDp = 28

    @Volatile
    private var styleTitleSp = 18

    @Volatile
    private var styleDark = 82

    /** 最近一次用的封面（改样式时要重新算底色） */
    private var lastArt: Bitmap? = null

    /**
     * 推入样式参数（幂等）。变化时**当场**重绘已有卡片，
     * 这样用户改完设置不用等下一次通知刷新。
     */
    fun setStyle(cornerDp: Int, titleSp: Int, darkPercent: Int) {
        val c = cornerDp.coerceIn(0, 44)
        val t = titleSp.coerceIn(12, 26)
        val d = darkPercent.coerceIn(0, 100)
        if (c == styleCornerDp && t == styleTitleSp && d == styleDark) return
        styleCornerDp = c
        styleTitleSp = t
        styleDark = d
        runCatching {
            cardRoot?.let { applyCardBackground(it, lastArt) }
            titleRef?.get()?.textSize = t.toFloat()
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    /** 收藏按钮（切换实心/空心需要引用） */
    private var heartBtn: ImageButton? = null
    private var heartOn = false
    private var accentColor = 0xFFE07A7A.toInt()

    /** 注入进模板的封面（更新时复用） */
    private var artView: ImageView? = null
    private var playBtn: ImageButton? = null
    private var cardRoot: ViewGroup? = null
    private var cardRef: WeakReference<ViewGroup>? = null
    private var lastArtKey: Any? = null
    private var timeNowView: TextView? = null
    private var timeTotalView: TextView? = null
    private var progressFill: View? = null
    private var progressTrack: ViewGroup? = null

    /** 被 GONE 压制的系统视图（rebind 恢复可见性时由 VISIBILITY.GUARD 钩子按回 GONE） */
    private val suppressed = ArrayList<WeakReference<View>>(8)

    /** 回调接口：媒体控制由 IslandController 提供 */
    interface MediaActions {
        fun previous()
        fun toggle()
        fun next()
    }

    fun resolveIds(context: Context) {
        if (idsResolved) return
        val r = context.resources
        titleId = android.R.id.title
        progressId = android.R.id.progress
        bodyId = r.getIdentifier("text", "id", "android")
        subtextId = r.getIdentifier("alt_subtext", "id", "android")
        rightIconId = r.getIdentifier("right_icon", "id", "android")
        mainColumnId = r.getIdentifier("notification_main_column", "id", "android")
        headerId = r.getIdentifier("notification_header", "id", "android")
        idsResolved = titleId != 0 && progressId != 0
    }

    /** 这个 row 是否是"含 A17 进度模板"的通知行 */
    fun isChipRow(row: View): Boolean {
        if (!idsResolved) return false
        return findTemplate(row) != null
    }

    /**
     * 就地改造（幂等，可反复调用）。
     *
     * @param row      含 A17 进度模板的 ExpandableNotificationRow
     * @param actions  媒体控制回调
     * @param log      日志
     */
    fun ensure(
        row: View,
        actions: MediaActions,
        log: IslandLogger
    ) {
        resolveIds(row.context)
        if (!idsResolved) return
        // 息屏（AOD）时全部停手：锁屏/AOD 的媒体控件与通知栏共用同一模板实例，
        // 这个时段的注入/扫描会搅乱 keyguard 布局并拖慢 udfps 指纹响应
        if (!isInteractive(row.context)) return
        // 模板根：tag="progress" 的那个 FrameLayout（expanded / promoted 两套模板共用）
        val template = findTemplate(row) ?: return
        // 整卡：模板根里那个垂直 LinearLayout
        val column = findColumn(template) ?: return

        // 背景与圆角：行背景透明，整卡变深色圆角
        restyleRowBackground(row)
        if (cardRef?.get() !== column) {
            val ctx = column.context
            column.setPadding(dp(ctx, 20), dp(ctx, 16), dp(ctx, 20), dp(ctx, 10))
            applyCardBackground(column, null)
            cardRef = WeakReference(column)
            // 注意：这里不能清 basePaddingStart——A17 的 SharedNotificationContainer
            // 会在宿主间复用/重新挂载同一个 mainColumn，清了之后下次会把它
            // 已经加过封面宽度的 paddingStart 当"原始值"再叠一层，越滚越大。
            // 映射按 view 记，view 换了自然会有新条目。
        }
        cardRoot = column

        val mainColumn = if (mainColumnId != 0) {
            column.findViewById<View>(mainColumnId) as? ViewGroup
        } else null

        if (!dumpedOnce) {
            dumpedOnce = true
            log.mark(
                "CardRestyle 命中 A17 进度模板；mainColumn paddingStart=" +
                    "${mainColumn?.paddingStart} mainColumn方向=" +
                    "${(mainColumn as? LinearLayout)?.orientation} 视图树 dump："
            )
            dumpTree(template, 0, log)
            // 1.5s 后再 dump 一次，对比模板 rebind 之后的状态
            handler.postDelayed({
                val t = cardRef?.get() ?: return@postDelayed
                log.mark("CardRestyle 二次 dump（rebind 后）：")
                dumpTree(t, 0, log)
            }, 1500L)
        }

        // ---------- 第一行：[封面] [歌名/歌手列] [App 图标] ----------
        val topRow = mainColumn?.parent as? ViewGroup ?: column.getChildAt(0) as? ViewGroup

        // 注意从 template 里找，不要从 row 找：A17 的 SharedNotificationContainer
        // 会在锁屏/通知栏之间复用同一模板实例，row 未必是它的祖先
        var art = template.findViewWithTag<ImageView>(TAG_ART)
        if (art == null && topRow != null) {
            val ctx = topRow.context
            art = ImageView(ctx).apply {
                tag = TAG_ART
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply {
                    cornerRadius = dp(ctx, 14).toFloat()
                    setColor(0x33FFFFFF)
                }
                clipToOutline = true
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            }
            // 无封面先给音符占位，等 update() 来真图（避免空灰块）
            art.setImageDrawable(Glyphs.create(ctx, Glyphs.MUSIC, 0x66FFFFFF.toInt()))
            art.scaleType = ImageView.ScaleType.CENTER
            val size = dp(ctx, ART_DP)
            val lp = if (topRow is FrameLayout) {
                FrameLayout.LayoutParams(size, size).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    marginStart = dp(ctx, 4)
                }
            } else {
                LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(ctx, 18) }
            }
            topRow.addView(art, 0, lp)
            artView = art
        }

        // mainColumn 里的系统文本全部 GONE 后它自身高度归零，无需再调 padding；
        // 标题改挂在顶层 FrameLayout 上（见下）。

        // 真机 dump 证实（A17 / PixelOS 17）：展开模板里 title / alt_subtext 都是 GONE，
        // 头部 notification_header 只露出 alt_title（app 名·时间的截断行），
        // 真正的正文在 id=text（PrecomputedImageFloatingTextView，不能安全改样式）。
        // 策略：藏头部 → 把系统文本的内容拷进自注入标题 → 系统文本 GONE。
        // ★ 为什么是 GONE 而不是 removeView：SystemUI 的 NotificationHeaderViewWrapper
        //   在 rebind 时会 findViewById(notification_header) 再 setTag，头被摘走就是
        //   NPE → SystemUI 崩溃循环（2026-10-29 真机血泪教训）。GONE 是安全的。
        // ★ rebind 会把可见性恢复成 VISIBLE，残影由 VISIBILITY.GUARD 钩子
        //   （SystemUiHook#hookViewVisibilityGuard）当场按回 GONE，见 [suppress]。
        column.findViewById<View>(headerId)?.let { suppress(it) }

        val sysTitle = mainColumn?.findViewById<View>(titleId) as? TextView
        val sysSub = mainColumn?.findViewById<View>(subtextId) as? TextView
        val sysText = mainColumn?.findViewById<View>(bodyId) as? TextView
        // 按内容非空挑选（A17 模板正文在 text；首次 ensure 时可能还没 bind 完，
        // 所以不能以"当前可见"为条件——压制后可见性恒为 GONE）。
        // ★ 必须 toString()：系统 text 里存的是 PrecomputedText，直接赋给别的
        //   TextView 会因排版参数不匹配抛 IllegalArgumentException，中断整个 ensure。
        var picked: CharSequence? = null
        for (v in listOfNotNull(sysText, sysTitle, sysSub)) {
            if (picked == null && !v.text.isNullOrBlank()) picked = v.text.toString()
            suppress(v)
        }

        // 标题：自注入 TextView。不放 mainColumn——实测它的宽度/高度都被模板
        // 约束（单行高，两行文本会被竖向裁掉），放进顶层 FrameLayout 用显式
        // LayoutParams 定位在封面右侧、垂直居中，最稳。
        var head = template.findViewWithTag<TextView>(TAG_TITLE)
        if (head == null && topRow != null) {
            val ctx = topRow.context
            head = TextView(ctx).apply {
                tag = TAG_TITLE
                textSize = styleTitleSp.toFloat()
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val lp = if (topRow is FrameLayout) {
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.START or Gravity.CENTER_VERTICAL
                ).apply {
                    marginStart = dp(ctx, ART_DP + 18)
                    marginEnd = dp(ctx, 12)
                }
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            topRow.addView(head, lp)
        }
        if (head != null && !picked.isNullOrBlank()) head.text = picked
        head?.let {
            // 样式可能被用户改过：每次 ensure 都把字号对齐（幂等，无副作用）
            if (it.textSize != styleTitleSp.toFloat()) it.textSize = styleTitleSp.toFloat()
            registerTitle(it)
        }
        // 右上角的 right_icon（A17 模板里是 mainColumn 的兄弟节点，悬浮在 END）
        // 显示的是通知 largeIcon——和左侧大封面重复，还会压住标题，压成 GONE。
        // rebind 恢复的可见性由 VISIBILITY.GUARD 钩子按回。
        template.findViewById<View>(rightIconId)?.let { suppress(it) }

        // ---------- 时间行 + 控制行（进度行下方） ----------
        val progress = column.findViewById<View>(progressId)
        val anchor = progress?.let { directChildOf(column, it) }
        if (anchor != null) {
            val idx = column.indexOfChild(anchor)
            val ctx = column.context
            // 插入顺序：先时间行/控制行（锚点之后），再自绘进度条顶到锚点位置，
            // 最后把系统进度行 GONE —— 最终顺序：[进度条][时间行][控制行]。
            if (column.findViewWithTag<View>(TAG_TIMES) == null) {
                column.addView(
                    buildTimesRow(ctx), idx + 1,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(ctx, 4), dp(ctx, 6), dp(ctx, 4), 0) }
                )
            }
            if (column.findViewWithTag<View>(TAG_CONTROLS + "_v") == null) {
                column.addView(
                    buildControlsRow(ctx, actions), idx + 2,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, dp(ctx, 6), 0, 0) }
                )
            }
            // 自绘进度条：系统的 NotificationProgressBar 在深色卡上对比度差
            // （segment 颜色来自通知样式，深色卡下几乎不可见，真机反馈"看不到"）。
            // 自己画一条 4dp 圆角条，颜色恒定可见。
            if (column.findViewWithTag<View>(TAG_PROGRESS) == null) {
                column.addView(
                    buildProgressRow(ctx), idx,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(ctx, 2), dp(ctx, 10), dp(ctx, 2), 0) }
                )
            }
            // 系统进度行压制（GONE + 登记，rebind 恢复由 VISIBILITY.GUARD 按回）
            suppress(anchor)
        }

        column.minimumHeight = 0
    }

    /** 模板根 = 树里 tag 为 "progress" 的 ViewGroup（有多个时优先实际显示、面积最大的） */
    fun findTemplate(row: View): ViewGroup? {
        val found = ArrayList<ViewGroup>(2)
        collectTemplates(row, found)
        if (found.isEmpty()) return null
        var best: ViewGroup? = null
        var bestArea = -1
        for (v in found) {
            if (!v.isShown) continue
            val area = v.width * v.height
            if (area > bestArea) {
                bestArea = area
                best = v
            }
        }
        return best ?: found[found.size - 1]
    }

    private fun collectTemplates(v: View, out: MutableList<ViewGroup>) {
        if (v is ViewGroup && v.tag == TEMPLATE_TAG) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectTemplates(v.getChildAt(i), out)
        }
    }

    /** 整卡 = 模板根里包含 progress 的最近垂直 LinearLayout */
    private fun findColumn(template: ViewGroup): LinearLayout? {
        val direct = template.getChildAt(0) as? LinearLayout
        if (direct != null && direct.orientation == LinearLayout.VERTICAL) return direct
        val stack = ArrayDeque<ViewGroup>()
        stack.add(template)
        while (stack.isNotEmpty()) {
            val g = stack.removeFirst()
            for (i in 0 until g.childCount) {
                val c = g.getChildAt(i)
                if (c is LinearLayout && c.orientation == LinearLayout.VERTICAL &&
                    c.findViewById<View>(progressId) != null
                ) return c
                if (c is ViewGroup) stack.add(c)
            }
        }
        return null
    }

    /** v 属于 column 的哪个直接子节点 */
    private fun directChildOf(column: ViewGroup, v: View): View? {
        var cur: View = v
        while (true) {
            val parent = cur.parent as? ViewGroup ?: return null
            if (parent === column) return cur
            cur = parent
        }
    }

    /**
     * 压制系统视图：GONE + 登记。
     * 单纯 GONE 会被音乐通知每秒的 rebind 恢复成 VISIBLE（残影），
     * 所以登记进 [suppressed]，由 VISIBILITY.GUARD 钩子在 rebind 恢复的
     * 第一时间按回 GONE——不摘视图，SystemUI 的 header wrapper 不会 NPE。
     */
    private fun suppress(v: View) {
        v.visibility = View.GONE
        if (suppressed.none { it.get() === v }) suppressed.add(WeakReference(v))
    }

    /** 供 VISIBILITY.GUARD 钩子查询：这个视图是否要强制 GONE（顺带清理失效引用） */
    fun isSuppressed(v: View): Boolean {
        val it = suppressed.iterator()
        var found = false
        while (it.hasNext()) {
            val s = it.next().get()
            if (s == null) {
                it.remove()
            } else if (s === v) {
                found = true
            }
        }
        return found
    }

    /**
     * rebind 后重压（由 `REBIND.AFTER` 钩子在
     * `NotificationHeaderViewWrapper#onContentUpdated` 之后调用）：
     * 每次模板 rebind 结束，系统会把 header/right_icon/text 恢复可见，
     * 这里第一时间全部按回 GONE，并把系统文本内容同步到注入标题。
     *
     * @param content 模板所在的内容视图（wrapper 的 mView）
     * @return 是否命中了 A17 进度模板
     */
    fun resuppress(content: View): Boolean {
        resolveIds(content.context)
        if (!idsResolved) return false
        val template = findTemplate(content) ?: return false
        val column = findColumn(template) ?: return false

        // ============ 没有注入内容的实例**不要压制**（用户反馈"展开什么都没有"）============
        //
        // A17 的 SharedNotificationContainer 会在不同宿主（通知栏 / 锁屏 / chip 展开）
        // 之间**复用模板实例**，但也可能新 inflate 一个还没被 ensure 处理过的实例。
        // 如果在这种实例上照样把系统文本 GONE 掉，而我们的注入标题/封面/控件
        // 又不在这棵树里 —— 用户看到的就是一张空白卡。
        //
        // 所以先看有没有注入标题：没有就完全不动，等下一次 ticker 的 ensure 来建。
        val hasInjected = template.findViewWithTag<TextView>(TAG_TITLE) != null
        if (!hasInjected) return false

        val mainColumn = if (mainColumnId != 0) {
            column.findViewById<View>(mainColumnId) as? ViewGroup
        } else null

        column.findViewById<View>(headerId)?.let { suppress(it) }
        val sysTitle = mainColumn?.findViewById<View>(titleId) as? TextView
        val sysSub = mainColumn?.findViewById<View>(subtextId) as? TextView
        val sysText = mainColumn?.findViewById<View>(bodyId) as? TextView
        var picked: CharSequence? = null
        for (v in listOfNotNull(sysText, sysTitle, sysSub)) {
            if (picked == null && !v.text.isNullOrBlank()) picked = v.text.toString()
            suppress(v)
        }
        template.findViewById<View>(rightIconId)?.let { suppress(it) }

        // 顺手把注入标题同步到最新内容（rebind 换歌时标题不再慢一拍）
        if (!picked.isNullOrBlank()) {
            template.findViewWithTag<TextView>(TAG_TITLE)?.text = picked
        }
        return true
    }

    /** 息屏/AOD 判定：不亮屏就不动系统视图树 */
    private fun isInteractive(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
    } catch (_: Throwable) {
        true
    }

    private var dumpedOnce = false

    /** 一次性诊断：把模板树（类名/id/tag/文本）打进日志，确认后可删 */
    private fun dumpTree(v: View, depth: Int, log: IslandLogger) {
        if (depth > 12) return
        val sb = StringBuilder()
        repeat(depth) { sb.append("  ") }
        sb.append(v.javaClass.simpleName)
        if (v.id != View.NO_ID) {
            runCatching { sb.append(" id=").append(v.resources.getResourceEntryName(v.id)) }
        }
        if (v.tag != null && v.tag != TEMPLATE_TAG) sb.append(" tag=").append(v.tag)
        (v as? TextView)?.let { t ->
            val s = t.text?.toString()
            if (!s.isNullOrBlank()) sb.append(" text=\"").append(s.take(30)).append("\"")
            sb.append(" ").append(t.textSize.toInt()).append("px")
        }
        sb.append(" vis=").append(if (v.visibility == View.VISIBLE) "V" else "G")
        sb.append(" [").append(v.left).append(",").append(v.top)
            .append("→").append(v.right).append(",").append(v.bottom).append("]")
        log.i(sb.toString())
        (v as? ViewGroup)?.let { g ->
            for (i in 0 until g.childCount) dumpTree(g.getChildAt(i), depth + 1, log)
        }
    }

    private fun restyleRowBackground(row: View) {
        val vg = row as? ViewGroup ?: return
        // NotificationBackgroundView（normal/dimmed）设为透明，
        // 否则系统会在圆角卡外面再画一层方角背景
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            if (c.javaClass.simpleName.contains("NotificationBackground")) {
                c.background = null
            }
        }
    }

    private fun applyCardBackground(root: ViewGroup, art: Bitmap?) {
        val ctx = root.context
        val bg = GradientDrawable().apply {
            cornerRadius = dp(ctx, styleCornerDp).toFloat()
            setColor(cardColor(art))
        }
        root.background = bg
        root.clipToOutline = true
        root.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
    }

    /** 深色卡片底：专辑取色按用户设的「暗度」压暗（无封面时用暖黑） */
    private fun cardColor(art: Bitmap?): Int {
        val base = if (art != null) {
            try {
                com.example.livenotification.island.util.AlbumColor.accent(art)
                    ?: 0xFF3A2F31.toInt()
            } catch (_: Throwable) {
                0xFF3A2F31.toInt()
            }
        } else 0xFF3A2F31.toInt()
        // 暗度 82 → 0.18（原有观感）；100 → 几乎纯黑；0 → 纯专辑色
        val t = ((100 - styleDark).coerceIn(0, 100)) / 100f
        return blend(0xFF161316.toInt(), base, t)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val ar = Color.red(a); val ag = Color.green(a); val ab = Color.blue(a)
        val br = Color.red(b); val bg = Color.green(b); val bb = Color.blue(b)
        return Color.rgb(
            (ar + (br - ar) * t).toInt(),
            (ag + (bg - ag) * t).toInt(),
            (ab + (bb - ab) * t).toInt()
        )
    }

    /** 00:15 / 03:13 时间行 */
    private fun buildTimesRow(ctx: Context): LinearLayout {
        val now = TextView(ctx).apply {
            text = "0:00"; textSize = 13f
            setTextColor(0x99FFFFFF.toInt())
        }
        val total = TextView(ctx).apply {
            text = "0:00"; textSize = 13f
            setTextColor(0x99FFFFFF.toInt())
        }
        timeNowView = now
        timeTotalView = total
        return LinearLayout(ctx).apply {
            tag = TAG_TIMES
            orientation = LinearLayout.HORIZONTAL
            addView(
                now,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(total)
        }
    }

    /** 自绘进度条：4dp 圆角轨道 + 亮色填充（对比度恒定，不依赖通知样式配色） */
    private fun buildProgressRow(ctx: Context): LinearLayout {
        val track = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 2).toFloat()
                setColor(0x26FFFFFF)
            }
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        val fill = View(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 2).toFloat()
                setColor(0xE6FFFFFF.toInt())
            }
        }
        track.addView(
            fill,
            FrameLayout.LayoutParams(
                0, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        progressFill = fill
        progressTrack = track
        return LinearLayout(ctx).apply {
            tag = TAG_PROGRESS
            orientation = LinearLayout.VERTICAL
            addView(
                track,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 4)
                )
            )
        }
    }

    /** [♡] [⏮] [⏯] [⏭] [↗] 控制行 */
    private fun buildControlsRow(ctx: Context, actions: MediaActions): LinearLayout {
        return LinearLayout(ctx).apply {
            tag = TAG_CONTROLS + "_v"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL

            // 尺寸按 3.5 密度核算过：五个按钮 + 间距必须塞进卡片内容宽
            // （约 1008px），否则 weight spacer 塌缩、输出按钮被 clipToOutline 裁掉
            fun btn(glyph: Int, desc: String, size: Int, onClick: () -> Unit): ImageButton {
                return ImageButton(ctx).apply {
                    contentDescription = desc
                    // 按压反馈：圆形波纹（之前纯透明背景点了没任何视觉反馈）
                    val rippleBg = android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(0x40FFFFFF),
                        null,
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                        }
                    )
                    background = rippleBg
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(Glyphs.create(ctx, glyph, Color.WHITE))
                    setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
                    isClickable = true
                    isFocusable = false
                    setOnClickListener { onClick() }
                }
            }

            heartBtn = btn(Glyphs.HEART_LINE, "收藏", 44) {
                heartOn = !heartOn
                heartBtn?.setImageDrawable(
                    Glyphs.create(
                        ctx,
                        if (heartOn) Glyphs.HEART_FILL else Glyphs.HEART_LINE,
                        if (heartOn) accentColor else Color.WHITE
                    )
                )
            }.also { addView(it, LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))) }

            addView(
                View(ctx),
                LinearLayout.LayoutParams(0, 1, 1f)
            )

            addView(
                btn(Glyphs.PREV, "上一首", 52) { actions.previous() },
                LinearLayout.LayoutParams(dp(ctx, 52), dp(ctx, 52))
            )

            addView(
                View(ctx),
                LinearLayout.LayoutParams(dp(ctx, 12), 1)
            )

            playBtn = btn(Glyphs.PAUSE, "播放/暂停", 60) { actions.toggle() }
                .also { addView(it, LinearLayout.LayoutParams(dp(ctx, 60), dp(ctx, 60))) }

            addView(
                View(ctx),
                LinearLayout.LayoutParams(dp(ctx, 12), 1)
            )

            addView(
                btn(Glyphs.NEXT, "下一首", 52) { actions.next() },
                LinearLayout.LayoutParams(dp(ctx, 52), dp(ctx, 52))
            )

            addView(
                View(ctx),
                LinearLayout.LayoutParams(0, 1, 1f)
            )

            addView(
                btn(Glyphs.CAST, "输出设备", 44) {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))
            )
        }
    }

    /**
     * 按快照刷新（由 ticker 周期调用）：封面、卡片底色、播放/暂停图标、时间、进度。
     */
    fun update(snap: MediaSnapshot) {
        val art = artView ?: return
        lastArt = snap.albumArt
        val key = snap.albumArt
        if (key !== lastArtKey) {
            lastArtKey = key
            if (snap.albumArt != null) {
                art.setImageBitmap(snap.albumArt)
                art.scaleType = ImageView.ScaleType.CENTER_CROP
            } else {
                // 无封面：给一个居中的音符 glyph 占位（之前是半透明灰块，观感突兀）
                art.setImageDrawable(
                    Glyphs.create(art.context, Glyphs.MUSIC, 0x66FFFFFF.toInt())
                )
                art.scaleType = ImageView.ScaleType.CENTER
            }
            cardRoot?.let { applyCardBackground(it, snap.albumArt) }
        }
        accentColor = try {
            com.example.livenotification.island.util.AlbumColor.accent(snap.albumArt)
                ?: 0xFFE07A7A.toInt()
        } catch (_: Throwable) {
            0xFFE07A7A.toInt()
        }
        playBtn?.setImageDrawable(
            Glyphs.create(
                playBtn!!.context,
                if (snap.playing) Glyphs.PAUSE else Glyphs.PLAY,
                Color.WHITE
            )
        )
        timeNowView?.text = fmt(snap.positionMs)
        timeTotalView?.text = fmt(snap.durationMs)
        // 自绘进度条
        val track = progressTrack
        val fill = progressFill
        if (track != null && fill != null && track.measuredWidth > 0 && snap.durationMs > 0) {
            val frac = (snap.positionMs.toFloat() / snap.durationMs.toFloat())
                .coerceIn(0f, 1f)
            val w = (track.measuredWidth * frac).toInt()
            if (fill.layoutParams.width != w) {
                fill.layoutParams.width = w
                fill.requestLayout()
            }
        }
    }

    private var titleRef: WeakReference<TextView>? = null

    fun registerTitle(t: TextView) {
        titleRef = WeakReference(t)
    }

    private fun fmt(ms: Long): String {
        val total = (ms / 1000).toInt()
        return "%d:%02d".format(total / 60, total % 60)
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /** 封面边长（dp）：A17 模板首行偏矮，96dp 与两行文字等高 */
    private const val ART_DP = 96
}
