package com.example.livenotification.lockwidgets

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF

/**
 * 1x1：电量。充电时标签变成「充电」，闪电画进电池里，不再额外占一行。
 *
 * ============ 为什么标签只有两个字 ============
 *
 * 1x1 卡在 560dpi 的机器上只有 69dp 见方，去掉左右各 11dp 只剩 47dp。
 * 「充电中」三个字在 9.5sp + 0.08 letterSpacing 下约 31dp，而右上角的电池图标
 * 从 41dp 开始 —— 两者**真的重叠了 1dp**，真机截图里字和图标是粘在一起的。
 *
 * 所以这里做了三件事：
 *   1. 标签收成两个字（电池 / 充电），给图标让出 12dp 的空隙；
 *   2. 图标改小到 8.6dp 高、并按标签的视觉中线对齐（原来比文字低 1.6dp，看着下坠）；
 *   3. 百分比按可用宽度**自适应缩字号**，100% 这种三位数不会顶到卡边。
 */
class BatteryCardView(
    context: Context,
    palette: WidgetPalette,
    slot: Int = 0
) : GlassCardView(context, palette, slot) {

    private var data = WidgetData()
    private val glyphBox = RectF()

    fun update(next: WidgetData) {
        data = next
        invalidate()
    }

    override fun onDrawContent(canvas: Canvas, w: Float, h: Float) {
        val pad = dp(10f)
        val minimal = palette.style == WidgetPrefs.STYLE_MINIMAL
        val labelSize = dp(if (minimal) 9f else 9.5f)

        labelPaint.textSize = labelSize
        val labelBaseline = pad + labelSize * 0.86f
        canvas.drawText(if (data.charging) "充电" else "电池", pad, labelBaseline, labelPaint)

        // 右上角小电池：高度固定、宽度按 1.9 比例，竖直方向和标签的视觉中线对齐
        val gh = dp(8.6f)
        val gw = gh * 1.9f
        val glyphCenterY = labelBaseline - labelSize * 0.34f
        glyphBox.set(w - pad - gw, glyphCenterY - gh / 2f, w - pad, glyphCenterY + gh / 2f)
        WidgetGlyphs.battery(canvas, glyphBox, glyphStroke, glyphFill, data.batteryLevel, data.charging)

        val pct = "${(data.batteryLevel * 100).toInt()}%"
        valuePaint.textSize = dp(if (minimal) 22f else 20f)
        val avail = (w - pad * 2f).coerceAtLeast(1f)
        val measured = valuePaint.measureText(pct)
        if (measured > avail) valuePaint.textSize *= avail / measured
        canvas.drawText(pct, pad, h - pad, valuePaint)
    }
}
