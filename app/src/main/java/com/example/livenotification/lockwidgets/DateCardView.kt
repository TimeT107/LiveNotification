package com.example.livenotification.lockwidgets

import android.content.Context
import android.graphics.Canvas

/** 1x1：日期。iOS 的固定写法是「星期在上、大号日号在下」。 */
class DateCardView(
    context: Context,
    palette: WidgetPalette,
    slot: Int = 1
) : GlassCardView(context, palette, slot) {

    private var data = WidgetData()

    fun update(next: WidgetData) {
        data = next
        invalidate()
    }

    override fun onDrawContent(canvas: Canvas, w: Float, h: Float) {
        val pad = dp(11f)
        val labelBaseline = pad + labelPaint.textSize * 0.86f
        canvas.drawText(data.weekday, pad, labelBaseline, labelPaint)

        // 月份放**右上角右对齐**：极简风格的大号日号会把左边的宽度吃光，
        // 原来"日号右边跟月份"的写法在那里会被截成空串（真机截图确认）。
        val monthWidth = subPaint.measureText(data.monthDay)
        if (data.monthDay.isNotEmpty() && pad + monthWidth < w - pad) {
            canvas.drawText(data.monthDay, w - pad - monthWidth, labelBaseline, subPaint)
        }

        canvas.drawText(data.dayNumber, pad, h - pad - dp(1f), valuePaint)
    }
}
