package com.example.livenotification.lockwidgets

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF

/** 2x1：下一个闹钟（左侧图标 + 两行文字）。 */
class AlarmCardView(
    context: Context,
    palette: WidgetPalette,
    slot: Int = 2
) : GlassCardView(context, palette, slot) {

    private var data = WidgetData()
    private val glyphBox = RectF()

    fun update(next: WidgetData) {
        data = next
        invalidate()
    }

    override fun onDrawContent(canvas: Canvas, w: Float, h: Float) {
        val pad = dp(12f)

        val gs = dp(23f)
        glyphBox.set(pad, (h - gs) / 2f - dp(1f), pad + gs, (h - gs) / 2f - dp(1f) + gs)
        WidgetGlyphs.alarmClock(canvas, glyphBox, glyphStroke, glyphFill)

        val textX = glyphBox.right + dp(10f)
        val textWidth = (w - textX - pad).coerceAtLeast(1f)
        val cy = h / 2f
        canvas.drawText("下一个闹钟", textX, cy - dp(4.5f), labelPaint)
        canvas.drawText(
            fitText(data.alarmText(), valuePaint, textWidth),
            textX, cy + dp(13f), valuePaint
        )
    }
}
