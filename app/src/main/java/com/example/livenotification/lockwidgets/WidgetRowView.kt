package com.example.livenotification.lockwidgets

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * iOS 锁屏组件行：4 个等宽槽位。
 *
 * 排版是固定的 4 格栅格 —— `[1x1][1x1][2x1]`，槽间距固定，正方形卡片正好一格。
 * 无论显示几张卡，整行永远是"4 格 + 3 道缝"，所以单位宽度只跟行宽有关：
 * 这样隐藏电量/日期时不会出现半格空隙，第三张卡自己把剩下的格子吃满。
 *
 * 显示哪些卡由 [WidgetPrefs.Settings] 决定（设置页可选），
 * 第三张卡固定为「下一个闹钟」。
 */
class WidgetRowView(context: Context, palette: WidgetPalette) : ViewGroup(context) {

    private val gap = (context.resources.displayMetrics.density * 10f).toInt()

    var settings: WidgetPrefs.Settings = WidgetPrefs.Settings()
        private set

    val batteryCard = BatteryCardView(context, palette, 0)
    val dateCard = DateCardView(context, palette, 1)
    val alarmCard = AlarmCardView(context, palette, 2)

    init {
        setClipChildren(false)
        setClipToPadding(false)
        addView(batteryCard)
        addView(dateCard)
        addView(alarmCard)
        applySettings(WidgetPrefs.Settings())
    }

    // ------------------------------------------------------------------ 数据

    fun update(data: WidgetData) {
        batteryCard.update(data)
        dateCard.update(data)
        alarmCard.update(data)
    }

    fun applySettings(next: WidgetPrefs.Settings) {
        settings = next
        batteryCard.visibility = if (next.showBattery) View.VISIBLE else View.GONE
        dateCard.visibility = if (next.showDate) View.VISIBLE else View.GONE

        requestLayout()
        invalidate()
    }

    fun applyPalette(palette: WidgetPalette) {
        batteryCard.palette = palette
        dateCard.palette = palette
        alarmCard.palette = palette
    }

    // ------------------------------------------------------------------ 布局

    /** 当前实际显示的卡（顺序即从左到右） */
    private fun visibleCards(): List<GlassCardView> {
        val out = ArrayList<GlassCardView>(3)
        if (settings.showBattery) out.add(batteryCard)
        if (settings.showDate) out.add(dateCard)
        out.add(alarmCard)
        return out
    }

    /** 第三张卡占用剩下的格子（1~4） */
    private fun thirdSpan(): Int {
        var span = 4
        if (settings.showBattery) span--
        if (settings.showDate) span--
        return span
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val unit = ((width - 3 * gap) / 4).coerceAtLeast(1)
        val heightExact = MeasureSpec.makeMeasureSpec(unit, MeasureSpec.EXACTLY)

        val third = thirdSpan()
        for (card in visibleCards()) {
            val span = if (card === batteryCard || card === dateCard) 1 else third
            val cardWidth = if (span <= 1) unit else unit * span + gap * (span - 1)
            card.measure(
                MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY),
                heightExact
            )
        }

        setMeasuredDimension(width, unit)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val h = measuredHeight
        var x = 0
        for (card in visibleCards()) {
            card.layout(x, 0, x + card.measuredWidth, h)
            x += card.measuredWidth + gap
        }
    }
}
