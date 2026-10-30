package com.example.livenotification.lockwidgets

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View

/**
 * 卡片基类。三种风格共用一套排版，只换"皮"：
 *
 *  · [WidgetPrefs.STYLE_GLASS]   液态玻璃 —— 竖向渐变 + 1dp 高光描边 + 文字投影。
 *    借鉴 iOS 锁屏小组件：圆角取短边 0.30（纯 1/8 圆会显方），
 *    顶部略亮底部略暗模拟受光面，没有那圈描边整块会糊进壁纸。
 *
 *  · [WidgetPrefs.STYLE_MONET]   莫奈色块 —— 三张卡各取一条 accent 色相的容器色做实色填充，
 *    配 on-container 文字。对比最强、最"Pixel"，不画渐变不画描边（实色上叠描边会发脏）。
 *
 *  · [WidgetPrefs.STYLE_MINIMAL] 极简线条 —— 只留一层极淡的白/黑蒙版 + 发丝描边 + 放大数字。
 *    最不抢壁纸，适合喜欢看壁纸的人。
 *
 * 颜色一律由 [WidgetPalette] 按 [slot] 提供（槽位决定莫奈色相），全部来自壁纸取色。
 */
abstract class GlassCardView(
    context: Context,
    palette: WidgetPalette,
    /** 槽位 0/1/2 —— 莫奈风格下三张卡各取一条色相 */
    val slot: Int
) : View(context) {

    var palette: WidgetPalette = palette
        set(value) {
            field = value
            applyColors()
            rebuildShader()
            invalidate()
        }

    protected val density = resources.displayMetrics.density

    protected val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    protected val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val subPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG)

    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = RectF()

    init {
        val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val regular = Typeface.create("sans-serif", Typeface.NORMAL)

        labelPaint.typeface = medium
        labelPaint.letterSpacing = 0.08f

        valuePaint.typeface = medium
        valuePaint.letterSpacing = -0.01f

        subPaint.typeface = regular

        strokePaint.style = Paint.Style.STROKE

        glyphStroke.style = Paint.Style.STROKE
        glyphStroke.strokeCap = Paint.Cap.ROUND
        glyphFill.style = Paint.Style.FILL

        applyColors()
    }

    protected fun applyColors() {
        val minimal = palette.style == WidgetPrefs.STYLE_MINIMAL

        labelPaint.textSize = dp(if (minimal) 9f else 9.5f)
        valuePaint.textSize = dp(if (minimal) 22f else 20f)
        subPaint.textSize = dp(if (minimal) 9.5f else 10f)

        strokePaint.strokeWidth = dp(if (minimal) 0.75f else 1f)
        glyphStroke.strokeWidth = dp(if (minimal) 1.25f else 1.4f)

        labelPaint.color = palette.secondaryText(slot)
        valuePaint.color = palette.primaryText(slot)
        // 极简没有底色，三级文字（0.58 透明度）在亮壁纸上会淡到看不见，
        // 提到和标签同级 —— 时间和地点是这张卡的核心信息，不能糊
        subPaint.color = if (minimal) {
            palette.secondaryText(slot)
        } else {
            palette.tertiaryText(slot)
        }
        strokePaint.color = palette.strokeColor(slot)
        glyphStroke.color = palette.accentColor(slot)
        glyphFill.color = palette.accentColor(slot)

        if (palette.usesTextShadow()) {
            // 玻璃卡背后是壁纸，靠一层淡投影保证可读性（iOS 也这么干）。
            // 极简没有底色，全靠这层影把字从壁纸里"拔"出来，所以更重一点。
            val strong = palette.style == WidgetPrefs.STYLE_MINIMAL
            val shadow = when {
                palette.dark && strong -> 0xB3000000.toInt()
                palette.dark -> 0x66000000
                strong -> 0x99FFFFFF.toInt()
                else -> 0x33FFFFFF
            }
            val radius = if (strong) 4.5f else 2.5f
            valuePaint.setShadowLayer(dp(radius), 0f, dp(1f), shadow)
            labelPaint.setShadowLayer(dp(radius), 0f, dp(1f), shadow)
            subPaint.setShadowLayer(dp(radius), 0f, dp(1f), shadow)
        } else {
            valuePaint.clearShadowLayer()
            labelPaint.clearShadowLayer()
            subPaint.clearShadowLayer()
        }

        pressedPaint.color = WidgetPalette.withAlpha(
            if (palette.dark) Color.WHITE else Color.BLACK,
            0.07f
        )
    }

    protected fun dp(v: Float): Float = v * density

    /**
     * 槽位填充色：玻璃取渐变两端，极简改成一层薄蒙版，莫奈取实色。
     *
     * 极简的蒙版方向必须和文字色相反：深色主题是白字，蒙版就得是**黑**的 ——
     * 之前写成"深色主题用白蒙版"，在亮壁纸上白字贴白蒙版，副标题直接看不见（真机截图确认）。
     *
     * 浓度也踩过坑：0.20 的蒙版在樱花这种高亮壁纸上平均亮度还有 140，
     * 白字照样糊。iOS 靠实时模糊才敢用低透明度，我们没有模糊，只能把纱帘织厚一点。
     * 0.55 仍然能看见壁纸的色相，但足够让白字立起来。
     */
    private fun resolveFill(top: Boolean): Int = when (palette.style) {
        WidgetPrefs.STYLE_MINIMAL -> WidgetPalette.withAlpha(
            if (palette.dark) Color.BLACK else Color.WHITE,
            if (top) 0.55f else 0.62f
        )
        else -> if (top) palette.fillTop(slot) else palette.fillBottom(slot)
    }

    /**
     * 文本截断（卡片宽度只有几十 dp，课程名动不动十几个字）。
     * 用 breakText 二分不如直接累加字符 —— 单行最多十几个汉字，没必要上二分。
     */
    protected fun fitText(text: String, paint: Paint, maxWidth: Float): String {
        if (text.isEmpty() || maxWidth <= 0f) return ""
        if (paint.measureText(text) <= maxWidth) return text
        val tail = "…"
        val tailWidth = paint.measureText(tail)
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + tailWidth > maxWidth) {
            end--
        }
        return if (end <= 0) "" else text.substring(0, end) + tail
    }

    private fun rebuildShader() {
        if (!palette.usesFill()) {
            fillPaint.shader = null
            fillPaint.color = Color.TRANSPARENT
            return
        }
        if (!palette.usesGradient()) {
            fillPaint.shader = null
            fillPaint.color = resolveFill(true)
            return
        }
        val h = height.toFloat()
        if (width > 0 && h > 0f) {
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                resolveFill(true), resolveFill(false), Shader.TileMode.CLAMP
            )
        }
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShader()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 尺寸/风格都可能变（折叠、旋转、换风格），每帧确认一次 shader 是否还对
        if (palette.usesFill() && palette.usesGradient()) {
            if (fillPaint.shader == null) rebuildShader()
        } else {
            fillPaint.shader = null
        }

        // 极简风格的圆角再大一点，看起来更像"浮在壁纸上的窗"而不是"贴了张膜"
        val radius = minOf(w, h) * if (palette.style == WidgetPrefs.STYLE_MINIMAL) 0.34f else 0.30f
        bounds.set(0f, 0f, w, h)
        if (palette.usesFill()) {
            canvas.drawRoundRect(bounds, radius, radius, fillPaint)
        }
        if (palette.usesStroke()) {
            canvas.drawRoundRect(bounds, radius, radius, strokePaint)
        }
        if (isPressed) {
            canvas.drawRoundRect(bounds, radius, radius, pressedPaint)
        }

        onDrawContent(canvas, w, h)
    }

    protected abstract fun onDrawContent(canvas: Canvas, w: Float, h: Float)
}
