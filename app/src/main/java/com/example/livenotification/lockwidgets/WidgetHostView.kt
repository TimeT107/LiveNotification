package com.example.livenotification.lockwidgets

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import java.util.ArrayDeque
import java.util.Locale

/**
 * 小组件浮层。
 *
 * ============ 层级（这就是为什么挂在 NotificationShadeWindowView 里）============
 *
 * NotificationShadeWindowView (FrameLayout)
 * ├─ scrim / status_bar_expanded / KeyguardRootView(原生锁屏内容)
 * ├─ 【本浮层】                    ← 插在 KeyguardRootView 之后
 * └─ SharedNotificationContainer(通知列表) / PIN 键盘 / 指纹动画
 *
 * 好处：不碰 KeyguardRootView 的内部结构（锁屏蓝图会重建它、re-挂载会崩），
 * 通知列表与密码键盘仍然压在我们上面，符合直觉。
 *
 * 位置：贴着原生时钟的下沿。不写死 dp —— 大/小号时钟、折叠机、旋转屏都能跟住。
 */
class WidgetHostView(
    context: Context,
    private val keyguardRoot: View,
    private val gate: WidgetGate
) : FrameLayout(context), ViewTreeObserver.OnPreDrawListener {

    companion object {
        private const val TICK_MS = 30_000L
        private const val POSITION_CHECK_MS = 300L
        private const val PALETTE_CHECK_MS = 1_000L
        private const val SCREEN_CHECK_MS = 1_000L
        /** 配置快照的轮询间隔：用户改完设置回锁屏，最多 1.5s 生效 */
        private const val PREFS_CHECK_MS = 1_500L
        /** @id/date_smartspace_view（SystemUI public.xml: 0x7f0a0284） */
        private const val DATE_SMARTSPACE_VIEW_ID = 0x7f0a0284
    }

    private val handler = Handler(Looper.getMainLooper())
    private val margin = dp(20)
    private val clockGap = dp(18)
    private val powerManager: android.os.PowerManager? =
        runCatching { context.getSystemService(android.os.PowerManager::class.java) }.getOrNull()

    private var palette = WidgetPalette.from(context)
    private var settings = WidgetPrefs.Settings()
    private val row = WidgetRowView(context, palette)

    private var clock: View? = null
    private var shouldBeVisible = false
    private var lastPositionCheck = 0L
    private var lastPaletteCheck = 0L
    private var lastScreenCheck = 0L
    private var lastPrefsCheck = 0L
    private var lastPrefsSignature = Long.MIN_VALUE
    private var tickerStarted = false
    private var clockDumped = false
    private var dateAnchor: View? = null
    private var notifStack: View? = null
    private var appliedShift = 0f

    private val tick = object : Runnable {
        override fun run() {
            refreshData()
            handler.postDelayed(this, TICK_MS)
        }
    }

    init {
        setClipChildren(false)
        setClipToPadding(false)
        setWillNotDraw(true)

        applyPrefs(WidgetPrefs.loadFromDisk())
        row.update(WidgetData.read(context))
        row.alpha = 0f
        row.visibility = View.INVISIBLE
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindClicks()
    }

    // ------------------------------------------------------------------ 配置

    /**
     * 应用一份配置快照（设置页写、这里读）。
     *
     * 换风格意味着换整块色板，所以连 [WidgetPalette] 一起重建；
     * 隐藏电量/日期会让第三张卡跨度变化，走 [WidgetRowView.applySettings] 触发重排。
     */
    private fun applyPrefs(loaded: WidgetPrefs.Settings?) {
        val s = loaded ?: WidgetPrefs.Settings()
        settings = s

        palette = WidgetPalette.from(context, s.style)
        row.applyPalette(palette)
        row.applySettings(s)

        WidgetLog.i(
            "配置：启用=${s.enabled} 风格=${styleName(s.style)} 电量=${s.showBattery} " +
                "日期=${s.showDate}"
        )

        if (!s.enabled) {
            row.animate().cancel()
            row.alpha = 0f
            row.visibility = View.INVISIBLE
        }
        if (tickerStarted) evaluateVisibility()
    }

    private fun styleName(v: Int): String = when (v) {
        WidgetPrefs.STYLE_MONET -> "莫奈色块"
        WidgetPrefs.STYLE_MINIMAL -> "极简线条"
        else -> "液态玻璃"
    }

    // ------------------------------------------------------------------ 生命周期

    fun start() {
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.addOnPreDrawListener(this)
        }
        if (!tickerStarted) {
            tickerStarted = true
            handler.postDelayed(tick, TICK_MS)
        }
        gate.onChange = { evaluateVisibility() }
        evaluateVisibility()
    }

    fun stop() {
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnPreDrawListener(this)
        }
        handler.removeCallbacks(tick)
        tickerStarted = false
        gate.onChange = null
        // 必须还原：否则我们再也不会跑，通知栈永远停在偏移后的位置
        runCatching { notifStack?.translationY = 0f; appliedShift = 0f }
    }

    private fun refreshData() {
        runCatching { row.update(WidgetData.read(context)) }
            .onFailure { WidgetLog.e("刷新数据失败", it) }
    }

    private fun bindClicks() {
        row.batteryCard.setOnClickListener {
            open(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        }
        row.dateCard.setOnClickListener {
            open(Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.APP_CALENDAR"))
        }
        row.alarmCard.setOnClickListener {
            open(Intent(AlarmClock.ACTION_SHOW_ALARMS))
        }
        // 课表卡点了去日历也没意义，保持不响应（按下有反馈但无跳转）
    }

    private fun open(intent: Intent) {
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(intent)
        }.onFailure { WidgetLog.w("启动失败：${it.message}") }
    }

    // ------------------------------------------------------------------ 可见性

    fun evaluateVisibility() {
        // 时钟只作为「位置锚点」，不作为显示的必要条件：
        // A17 的大/小号时钟是两套视图，隐藏那个 alpha=0 但仍在树里，
        // 拿它当门禁会把小组件永久卡死在不可见（真机实测踩到）。
        val show = settings.enabled && gate.shouldShow()
        if (show == shouldBeVisible) return
        shouldBeVisible = show
        WidgetLog.i("可见性 -> $show（${gate.describe()}）")

        row.animate().cancel()
        if (show) {
            row.visibility = View.VISIBLE
            row.animate().alpha(1f).setDuration(220L).start()
            refreshData()
            applyNotificationShift()
            logGeometry("显示")
        } else {
            applyNotificationShift()
            row.animate().alpha(0f).setDuration(140L)
                .withEndAction { if (!shouldBeVisible) row.visibility = View.INVISIBLE }
                .start()
        }
    }

    /** 把几何信息写进日志：盲测时靠这行判断位置对不对 */
    private fun logGeometry(reason: String) {
        WidgetLog.i(
            "$reason 几何：容器=${width}x$height 行 top=${row.top} h=${row.measuredHeight} " +
                "时钟bottom=${clockBottomInHost()} 日期bottom=${dateBottomInHost()} " +
                "通知栈=${notifStack?.let { "${it.javaClass.simpleName} ty=${it.translationY}" }}"
        )
    }

    private fun clockVisible(): Boolean {
        val c = clock ?: return false
        return c.isShown && c.alpha > 0.3f
    }

    // ------------------------------------------------------------------ 布局

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        row.measure(
            MeasureSpec.makeMeasureSpec((width - margin * 2).coerceAtLeast(1), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rowHeight = row.measuredHeight
        val rowTop = resolveRowTop(height, rowHeight)
        row.layout(margin, rowTop, width - margin, rowTop + rowHeight)
    }

    private fun resolveRowTop(containerHeight: Int, rowHeight: Int): Int {
        // 锚点取「时钟下沿」和「日期/天气下沿」里更靠下的那个：
        // Pixel 的日期就在时钟下面，只锚时钟会把日期压在卡片上（真机实测）。
        val anchor = maxOf(clockBottomInHost(), dateBottomInHost())
        val raw = if (anchor > 0) anchor + clockGap
        else (containerHeight * 0.36f).toInt()
        val min = dp(96)
        val max = maxOf(min, (containerHeight * 0.66f).toInt() - rowHeight)
        return raw.coerceIn(min, max)
    }

    /** 日期/天气（smartspace）下沿；找不到返回 -1 */
    private fun dateBottomInHost(): Int {
        // 日期视图会被 SystemUI 重建（换壁纸/换主题/进出 AOD），旧引用要主动作废
        if (dateAnchor?.isAttachedToWindow == false) dateAnchor = null
        val v = dateAnchor ?: findDateAnchor()?.also { dateAnchor = it } ?: return -1
        if (!v.isAttachedToWindow || v.height <= 0) return -1
        val pos = IntArray(2)
        val self = IntArray(2)
        v.getLocationOnScreen(pos)
        getLocationOnScreen(self)
        return pos[1] + v.height - self[1]
    }

    /**
     * 找「日期/天气」那一行。A17 里它是 smartspace 家族的视图，
     * Smartspacer 之类的模块也可能换成自己的实现，所以按类名 + id 双路匹配。
     */
    private fun findDateAnchor(): View? {
        val windowRoot = (keyguardRoot.parent as? ViewGroup) ?: keyguardRoot
        var best: View? = null
        var bestBottom = Int.MIN_VALUE
        val queue = ArrayDeque<View>()
        queue.add(windowRoot)
        while (queue.isNotEmpty()) {
            val v = queue.poll() ?: continue
            if (v.visibility != View.VISIBLE || v.height <= 0) continue
            val name = v.javaClass.simpleName.lowercase(Locale.ROOT)
            val looksLikeDate = name.contains("smartspace") ||
                name.contains("dateweather") ||
                v.id == DATE_SMARTSPACE_VIEW_ID
            if (looksLikeDate && !name.contains("bc_")) {
                val bottom = v.top + v.height
                if (bottom > bestBottom) {
                    bestBottom = bottom
                    best = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        best?.let { WidgetLog.i("日期锚点：${it.javaClass.simpleName} h=${it.height}") }
        return best
    }

    /**
     * 通知栈（锁屏的媒体卡片/通知卡片都在里面）。
     * 组件要占一条带，就得把它整体下移 —— 只改 translationY，不动结构、不动 LayoutParams，
     * 和锁屏岛「只改 visibility」是同一档风险。
     */
    private fun findNotifStack(): View? {
        val windowRoot = (keyguardRoot.parent as? ViewGroup) ?: keyguardRoot
        val queue = ArrayDeque<View>()
        queue.add(windowRoot)
        while (queue.isNotEmpty()) {
            val v = queue.poll() ?: continue
            if (v.javaClass.simpleName.equals("NotificationStackScrollLayout", ignoreCase = true)) {
                return v
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    /** 给组件让出高度：可见时把通知栈整体下移，隐藏时还原 */
    private fun applyNotificationShift() {
        val stack = notifStack ?: findNotifStack()?.also {
            notifStack = it
            WidgetLog.i("通知栈：${it.javaClass.simpleName}")
        } ?: return
        val target = if (shouldBeVisible) (row.measuredHeight + clockGap).toFloat() else 0f
        if (kotlin.math.abs(stack.translationY - target) < 1f) return
        stack.translationY = target
        appliedShift = target
    }

    /** 时钟下沿在浮层坐标系中的 Y；找不到返回 -1 */    private fun clockBottomInHost(): Int {
        val c = clock ?: return -1
        if (!c.isAttachedToWindow || c.height <= 0) return -1
        val clockPos = IntArray(2)
        val selfPos = IntArray(2)
        c.getLocationOnScreen(clockPos)
        getLocationOnScreen(selfPos)
        return clockPos[1] + c.height - selfPos[1]
    }

    /**
     * 在原生锁屏树里找时钟。
     *
     * A17 同时存在大号/小号两套时钟视图（还有 AOD 那一套），
     * 所以不能"取最高的"就完事 —— 优先取真正在显示的（isShown 且 alpha 够大），
     * 没有的话再退化到最高的那个（只用来当位置锚点）。
     */
    private fun findClock(): View? {
        val candidates = ArrayList<View>()
        val queue = ArrayDeque<View>()
        queue.add(keyguardRoot)
        while (queue.isNotEmpty()) {
            val v = queue.poll() ?: continue
            if (v.visibility != View.VISIBLE) continue
            val name = v.javaClass.simpleName.lowercase(Locale.ROOT)
            if (name.contains("clock") && !name.contains("preview") && v.height > dp(40)) {
                candidates.add(v)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        if (candidates.isEmpty()) return null

        if (!clockDumped) {
            clockDumped = true
            candidates.take(6).forEach {
                WidgetLog.i(
                    "时钟候选：${it.javaClass.simpleName} h=${it.height} " +
                        "shown=${it.isShown} alpha=${it.alpha} id=0x${Integer.toHexString(it.id)}"
                )
            }
        }

        val shown = candidates.filter { it.isShown && it.alpha > 0.3f }
        return (if (shown.isNotEmpty()) shown else candidates).maxByOrNull { it.height }
    }

    // ------------------------------------------------------------------ 每帧跟随

    override fun onPreDraw(): Boolean {
        runCatching {
            val now = SystemClock.uptimeMillis()

            if (now - lastPositionCheck > POSITION_CHECK_MS) {
                lastPositionCheck = now

                // 重新挑时钟（大/小号切换、AOD 切换都会换实例）——限频在 300ms 内做
                if (clock == null || !clockVisible()) {
                    val picked = findClock()
                    if (picked !== clock) {
                        clock = picked
                        if (picked != null) {
                            WidgetLog.i("时钟锚点：${picked.javaClass.simpleName} h=${picked.height}")
                        }
                    }
                }

                val desired = resolveRowTop(height, row.measuredHeight)
                if (row.top != desired) {
                    row.offsetTopAndBottom(desired - row.top)
                }
                applyNotificationShift()
                // 通知栏/密码界面/微件界面的可见性没有回调可挂，按帧轮询（已限频）
                gate.pollOverlayState()
                evaluateVisibility()
            }

            if (now - lastScreenCheck > SCREEN_CHECK_MS) {
                lastScreenCheck = now
                val interactive = powerManager?.isInteractive ?: true
                if (interactive != gate.screenOn) {
                    gate.screenOn = interactive
                    evaluateVisibility()
                }
            }

            if (shouldBeVisible && now - lastPaletteCheck > PALETTE_CHECK_MS) {
                lastPaletteCheck = now
                val fresh = WidgetPalette.from(context, settings.style)
                if (fresh.dark != palette.dark ||
                    fresh.style != palette.style ||
                    fresh.glassTop != palette.glassTop
                ) {
                    palette = fresh
                    row.applyPalette(fresh)
                }
            }

            // 设置页改了配置：按 mtime 判断，变了才重读文件（免得上锁期间每秒读盘）
            if (now - lastPrefsCheck > PREFS_CHECK_MS) {
                lastPrefsCheck = now
                val sig = WidgetPrefs.diskSignature()
                if (sig != lastPrefsSignature) {
                    lastPrefsSignature = sig
                    applyPrefs(WidgetPrefs.loadFromDisk())
                }
            }

            // 时钟自己淡出时（下拉通知栏的中途）跟着一起淡
            val clockAlpha = clock?.let { if (it.isAttachedToWindow) it.alpha else 1f } ?: 1f
            if (shouldBeVisible) {
                val target = clockAlpha.coerceIn(0f, 1f)
                if (kotlin.math.abs(row.alpha - target) > 0.01f && row.animation == null) {
                    row.alpha = target
                }
            }
        }.onFailure { WidgetLog.e("preDraw 异常", it) }
        return true
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()
}
