package com.example.livenotification.lockwidgets

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/**
 * 手绘图标。不用字体图标也不用 SVG：卡片只有几十 dp，
 * 字体图标的基线/内边距在各设备上不一致，自绘才能保证比例恒定。
 */
object WidgetGlyphs {

    /** 横向电池：外框 + 正极凸点 + 内部电量填充（充电时画一道闪电） */
    fun battery(
        canvas: Canvas,
        box: RectF,
        stroke: Paint,
        fill: Paint,
        level: Float,
        charging: Boolean
    ) {
        val h = box.height()
        val tipW = h * 0.16f
        val tipH = h * 0.40f
        val r = h * 0.22f

        val body = RectF(box.left, box.top, box.right - tipW - h * 0.10f, box.bottom)
        stroke.style = Paint.Style.STROKE
        canvas.drawRoundRect(body, r, r, stroke)

        val tip = RectF(
            body.right + h * 0.10f,
            box.centerY() - tipH / 2f,
            box.right,
            box.centerY() + tipH / 2f
        )
        fill.style = Paint.Style.FILL
        canvas.drawRoundRect(tip, tipH * 0.35f, tipH * 0.35f, fill)

        val inset = h * 0.16f
        val inner = RectF(
            body.left + inset, body.top + inset,
            body.right - inset, body.bottom - inset
        )
        if (charging) {
            // 充电时画闪电而不是把电池涂满：
            // 涂满在 8~9dp 的高度上就是一坨色块，看不出"正在充"这件事。
            bolt(canvas, inner, fill)
            return
        }
        val w = inner.width() * level.coerceIn(0f, 1f)
        if (w > 0.5f) {
            val part = RectF(inner.left, inner.top, inner.left + maxOf(w, inset), inner.bottom)
            canvas.drawRoundRect(part, r * 0.6f, r * 0.6f, fill)
        }
    }

    /** 闪电：按外接矩形归一化，宽高比固定，小尺寸下也不会糊成一团 */
    private fun bolt(canvas: Canvas, box: RectF, fill: Paint) {
        val w = box.width()
        val h = box.height()
        val path = android.graphics.Path()
        path.moveTo(box.left + w * 0.58f, box.top)
        path.lineTo(box.left + w * 0.14f, box.top + h * 0.58f)
        path.lineTo(box.left + w * 0.46f, box.top + h * 0.58f)
        path.lineTo(box.left + w * 0.36f, box.bottom)
        path.lineTo(box.left + w * 0.86f, box.top + h * 0.40f)
        path.lineTo(box.left + w * 0.52f, box.top + h * 0.40f)
        path.close()
        fill.style = Paint.Style.FILL
        canvas.drawPath(path, fill)
    }


    /** 闹钟：圆环 + 双耳 + 指针（iOS 那颗闹钟图标的极简版） */
    fun alarmClock(canvas: Canvas, box: RectF, stroke: Paint, hand: Paint) {
        val cx = box.centerX()
        val cy = box.centerY()
        val ry = box.height() * 0.38f
        val rx = box.width() * 0.38f
        val yOffset = box.height() * 0.07f

        stroke.style = Paint.Style.STROKE
        canvas.drawOval(
            RectF(cx - rx, cy - ry + yOffset, cx + rx, cy + ry + yOffset),
            stroke
        )

        canvas.drawLine(cx - rx * 0.70f, cy - ry * 0.66f + yOffset, cx - rx * 1.00f, cy - ry * 1.14f + yOffset, stroke)
        canvas.drawLine(cx + rx * 0.70f, cy - ry * 0.66f + yOffset, cx + rx * 1.00f, cy - ry * 1.14f + yOffset, stroke)
        canvas.drawLine(cx - rx * 0.42f, cy + ry * 0.90f + yOffset, cx - rx * 0.60f, cy + ry * 1.22f + yOffset, stroke)
        canvas.drawLine(cx + rx * 0.42f, cy + ry * 0.90f + yOffset, cx + rx * 0.60f, cy + ry * 1.22f + yOffset, stroke)

        hand.style = Paint.Style.STROKE
        canvas.drawLine(cx, cy + yOffset, cx, cy - ry * 0.44f + yOffset, hand)
        canvas.drawLine(cx, cy + yOffset, cx + rx * 0.42f, cy + yOffset, hand)
    }

    /**
     * 课本/课表：一本摊开的小书（书脊 + 左右两页 + 两行字）。
     * 不用"日历"是因为闹钟图标已经是个圆，再来个方框会显得杂乱；
     * 书形在 20dp 下也能认出来。
     */
    fun lecture(canvas: Canvas, box: RectF, stroke: Paint, fill: Paint) {
        val w = box.width()
        val h = box.height()
        val cx = box.centerX()

        val top = box.top + h * 0.16f
        val bottom = box.bottom - h * 0.12f
        val left = box.left + w * 0.04f
        val right = box.right - w * 0.04f
        val r = h * 0.10f

        stroke.style = Paint.Style.STROKE
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, stroke)

        // 书脊
        canvas.drawLine(cx, top, cx, bottom, stroke)

        // 两页各一条"文字线"
        val lineInsetX = w * 0.16f
        val lineY = top + (bottom - top) * 0.55f
        canvas.drawLine(left + lineInsetX, lineY, cx - w * 0.10f, lineY, stroke)
        canvas.drawLine(cx + w * 0.10f, lineY, right - lineInsetX, lineY, stroke)

        // 顶部一个实心小书签，让图标在浅色卡片上也有个视觉重心
        fill.style = Paint.Style.FILL
        canvas.drawRect(
            cx - w * 0.05f, top,
            cx + w * 0.05f, top + (bottom - top) * 0.30f,
            fill
        )
    }
}
