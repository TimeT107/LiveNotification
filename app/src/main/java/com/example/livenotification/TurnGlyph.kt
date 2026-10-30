package com.example.livenotification

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * 导航转向箭头图标（给状态芯片 / 通知小图标用）。
 *
 * ============ 为什么自己画 ============
 *
 * 芯片的图标位置就是通知的 `smallIcon`。以前导航通知用的是 `ic_noise`
 * （一个和导航毫无关系的图标），芯片上只能看到一团噪音图形 ——
 * 用户反馈"导航时的 chip 图标应该显示应该显示的箭头"。
 *
 * 高德自己也会回传一张转向箭头位图（`NavigationData.icon`），但那是**截图**，
 * 尺寸/留白/颜色都不可控，而且经常取不到。所以按转向文字自绘一套：
 * 白线 + 圆头 + 统一重心，smallIcon 被系统染成单色后依然是清晰的箭头轮廓。
 *
 * 距离（「多少米」）不进图标 —— 状态栏图标只有 24dp，塞文字必然糊；
 * 距离走芯片文字（`chipText()` 里已经是「80m 右转」）。
 */
object TurnGlyph {

    enum class Kind { STRAIGHT, LEFT, RIGHT, U_TURN, ROUNDABOUT, ARRIVAL }

    /** 从高德的转向文字猜箭头类型（拿不到就直行） */
    fun kindOf(turn: String?): Kind {
        val t = turn.orEmpty()
        if (t.isEmpty()) return Kind.STRAIGHT
        return when {
            t.contains("掉头") || t.contains("调头") -> Kind.U_TURN
            t.contains("环岛") || t.contains("转盘") -> Kind.ROUNDABOUT
            t.contains("到达") || t.contains("终点") || t.contains("目的地") -> Kind.ARRIVAL
            t.contains("左") -> Kind.LEFT
            t.contains("右") -> Kind.RIGHT
            else -> Kind.STRAIGHT
        }
    }

    /**
     * 画一枚箭头。
     *
     * @param sizePx 位图边长（建议 96：通知 smallIcon 会被系统按 24dp 缩放，
     *               给 4 倍余量在 3.5 密度屏上依然锐利）
     */
    fun bitmap(turn: String?, sizePx: Int = 96, color: Int = Color.WHITE): Bitmap {
        val s = sizePx.coerceIn(24, 512).toFloat()
        val bmp = Bitmap.createBitmap(s.toInt(), s.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = s * 0.13f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        draw(c, p, kindOf(turn), s)
        return bmp
    }

    private fun draw(c: Canvas, p: Paint, kind: Kind, s: Float) {
        // 统一坐标系：x 向右、y 向下，留 14% 内边距
        val pad = s * 0.14f
        val left = pad
        val right = s - pad
        val top = pad
        val bottom = s - pad
        val cx = s / 2f
        val midY = s * 0.52f

        when (kind) {
            Kind.STRAIGHT -> {
                c.drawLine(cx, bottom, cx, midY, p)
                arrowHead(c, p, cx, top, 0f)
            }

            Kind.LEFT -> {
                // 竖干在右，横臂向左，箭头指左
                val stemX = s * 0.72f
                c.drawLine(stemX, bottom, stemX, midY, p)
                c.drawLine(stemX, midY, left + s * 0.12f, midY, p)
                arrowHead(c, p, left, midY, -90f)
            }

            Kind.RIGHT -> {
                val stemX = s * 0.28f
                c.drawLine(stemX, bottom, stemX, midY, p)
                c.drawLine(stemX, midY, right - s * 0.12f, midY, p)
                arrowHead(c, p, right, midY, 90f)
            }

            Kind.U_TURN -> {
                // 左竖干上升 → 半圆掉头 → 右竖干下行 + 箭头向下
                val stemX = s * 0.30f
                c.drawLine(stemX, bottom, stemX, s * 0.46f, p)
                val r = s * 0.20f
                val arc = RectF(stemX, s * 0.26f, stemX + 2 * r, s * 0.26f + 2 * r)
                c.drawArc(arc, 180f, -180f, false, p)
                val rightX = stemX + 2 * r
                c.drawLine(rightX, s * 0.46f, rightX, s * 0.72f, p)
                arrowHead(c, p, rightX, s * 0.82f, 180f)
            }

            Kind.ROUNDABOUT -> {
                val r = s * 0.20f
                c.drawCircle(cx, midY + s * 0.04f, r, p)
                c.drawLine(cx, bottom, cx, midY + s * 0.04f + r, p)
                arrowHead(c, p, cx, midY - r - s * 0.02f, 0f)
            }

            Kind.ARRIVAL -> {
                // 目的地小旗：杆 + 三角旗
                val poleX = s * 0.34f
                c.drawLine(poleX, bottom, poleX, top, p)
                val flag = Path().apply {
                    moveTo(poleX, top)
                    lineTo(right, top + s * 0.14f)
                    lineTo(poleX, top + s * 0.28f)
                    close()
                }
                c.drawPath(flag, Paint(p).apply { style = Paint.Style.FILL })
            }
        }
    }

    /**
     * 箭头头部：三角填充。
     *
     * @param deg 箭头指向（0=向上，90=向右，-90=向左，180=向下）
     */
    private fun arrowHead(c: Canvas, p: Paint, x: Float, y: Float, deg: Float) {
        val s = c.width.toFloat()
        val len = s * 0.22f
        val half = s * 0.13f
        val path = Path()
        path.moveTo(x, y)
        val rad = Math.toRadians(deg.toDouble())
        val dx = Math.sin(rad).toFloat()
        val dy = -Math.cos(rad).toFloat()
        // 两个后侧顶点 = 尖端沿反方向退 len，再左右各偏 half
        val bx = x - dx * len
        val by = y - dy * len
        val px = -dy
        val py = dx
        path.lineTo(bx + px * half, by + py * half)
        path.lineTo(bx - px * half, by - py * half)
        path.close()
        c.drawPath(path, Paint(p).apply { style = Paint.Style.FILL })
    }
}
