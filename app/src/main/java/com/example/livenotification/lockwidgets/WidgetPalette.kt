package com.example.livenotification.lockwidgets

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * 小组件的取色板 —— 版式学 iOS，颜色全部来自 Pixel 的莫奈取色。
 *
 * ============ 取色来源 ============
 *
 * 直接读 framework 的 `android.R.color.system_accent1_*` / `system_neutral1_*`。
 * 这些资源在 SystemUI 进程里已经被「壁纸取色」的 RRO overlay 覆盖，
 * 所以拿到的一定是当前壁纸的动态色板 —— 不需要在模块里重跑量化算法。
 *
 * ============ 三种风格 ============
 *
 *  · [STYLE_GLASS]   液态玻璃：半透明深浅渐变 + 顶部高光 + 1dp 内描边，文字纯白/深黑；
 *  · [STYLE_MONET]   莫奈色块：三张卡各用一块莫奈容器色实色填充 + on-container 文字，
 *                    对比最强、最"Pixel"，也不用画模糊（更省电）；
 *  · [STYLE_MINIMAL] 极简线条：几乎不填充，只剩发丝描边 + 大数字，最不抢壁纸。
 *
 * 风格由用户在设置里选，通过 `widgets.txt` 快照传到 SystemUI。
 */
class WidgetPalette private constructor(
    /** 当前是否深色（决定文字黑白与玻璃明暗，不决定色相） */
    val dark: Boolean,
    val style: Int,
    /** 玻璃渐变：顶部略亮 —— 模拟 iOS 液态玻璃的受光 */
    val glassTop: Int,
    val glassBottom: Int,
    /** 1dp 描边 */
    val stroke: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textTertiary: Int,
    /** 强调色：图标、进度 */
    val accent: Int,
    /** 莫奈风格：三张卡的容器色（按槽位） */
    val solidFills: IntArray,
    /** 莫奈风格：容器上的主文字色 */
    val onSolid: IntArray,
    /** 莫奈风格：容器上的次级文字色 */
    val onSolidDim: IntArray
) {

    /** 某槽位的卡片填充色（顶部/底部，玻璃风格才有区别） */
    fun fillTop(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        solidFills[slot % solidFills.size]
    } else {
        glassTop
    }

    fun fillBottom(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        solidFills[slot % solidFills.size]
    } else {
        glassBottom
    }

    fun strokeColor(slot: Int): Int = when (style) {
        // 实色卡不需要描边（描边会让它看起来脏）
        WidgetPrefs.STYLE_MONET -> Color.TRANSPARENT
        // 极简没有底色，这一圈描边是唯一定形的元素，得亮一点
        WidgetPrefs.STYLE_MINIMAL -> withAlpha(if (dark) Color.WHITE else Color.BLACK, 0.34f)
        else -> stroke
    }

    fun primaryText(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        onSolid[slot % onSolid.size]
    } else {
        textPrimary
    }

    fun secondaryText(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        onSolidDim[slot % onSolidDim.size]
    } else {
        textSecondary
    }

    fun accentColor(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        onSolid[slot % onSolid.size]
    } else {
        accent
    }

    /** 三级文字（时间/地点这类"看得见但别抢"的信息） */
    fun tertiaryText(slot: Int): Int = if (style == WidgetPrefs.STYLE_MONET) {
        withAlpha(onSolidDim[slot % onSolidDim.size], 0.86f)
    } else {
        textTertiary
    }

    /**
     * 这一风格要不要画竖向渐变。
     * 莫奈色块是实色卡片；玻璃和极简都带一点点上下差，看着才不是一块贴纸。
     */
    fun usesGradient(): Boolean = style != WidgetPrefs.STYLE_MONET

    /**
     * 要不要画底色。
     *
     * 极简风格**完全不画**：只剩一圈发丝描边和大号文字，壁纸原样透出来。
     * 之前给它留了 20%~55% 的蒙版，结果在亮壁纸上要么糊成白字贴白底，
     * 要么加深到 0.55 就跟玻璃长得一模一样 —— 两头不靠。
     * 干脆不要底色，靠描边定形、靠文字投影保证可读性，才是"极简"该有的样子。
     */
    fun usesFill(): Boolean = style != WidgetPrefs.STYLE_MINIMAL

    /** 这一风格要不要画描边（莫奈实色卡不画，画了显脏） */
    fun usesStroke(): Boolean = style != WidgetPrefs.STYLE_MONET

    /**
     * 文字投影。莫奈实色卡的底是干净的实色，投影只会发糊；
     * 玻璃和极简背后都是壁纸，没这层淡淡的影，字在杂乱壁纸上就读不清。
     */
    fun usesTextShadow(): Boolean = style != WidgetPrefs.STYLE_MONET

    companion object {

        fun from(ctx: Context, style: Int = WidgetPrefs.STYLE_GLASS): WidgetPalette {
            val night = (ctx.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

            val n50 = color(ctx, android.R.color.system_neutral1_50, Color.WHITE)
            val n100 = color(ctx, android.R.color.system_neutral1_100, Color.WHITE)
            val n200 = color(ctx, android.R.color.system_neutral1_200, 0xFFE3E3E3.toInt())
            val n300 = color(ctx, android.R.color.system_neutral1_300, 0xFFC7C7C7.toInt())
            val n700 = color(ctx, android.R.color.system_neutral1_700, 0xFF5C5C5C.toInt())
            val n800 = color(ctx, android.R.color.system_neutral1_800, 0xFF3A3A3A.toInt())
            val n900 = color(ctx, android.R.color.system_neutral1_900, 0xFF1F1F1F.toInt())
            val n1000 = color(ctx, android.R.color.system_neutral1_1000, Color.BLACK)

            val a100 = color(ctx, android.R.color.system_accent1_100, 0xFFD6E3FF.toInt())
            val a200 = color(ctx, android.R.color.system_accent1_200, 0xFFAEC6FF.toInt())
            val a600 = color(ctx, android.R.color.system_accent1_600, 0xFF3F5F90.toInt())
            val a700 = color(ctx, android.R.color.system_accent1_700, 0xFF274777.toInt())
            val a900 = color(ctx, android.R.color.system_accent1_900, 0xFF001B3D.toInt())

            // 另外两条莫奈色相（accent2/accent3），莫奈风格的三张卡各取一条
            val b100 = color(ctx, android.R.color.system_accent2_100, 0xFFF6E1D0.toInt())
            val b600 = color(ctx, android.R.color.system_accent2_600, 0xFF7A5230.toInt())
            val b700 = color(ctx, android.R.color.system_accent2_700, 0xFF5C3A1C.toInt())
            val b900 = color(ctx, android.R.color.system_accent2_900, 0xFF2A1503.toInt())

            val c100 = color(ctx, android.R.color.system_accent3_100, 0xFFD9E7D2.toInt())
            val c600 = color(ctx, android.R.color.system_accent3_600, 0xFF4A6B3E.toInt())
            val c700 = color(ctx, android.R.color.system_accent3_700, 0xFF33512A.toInt())
            val c900 = color(ctx, android.R.color.system_accent3_900, 0xFF10220B.toInt())

            // 实色容器：浅色主题用"极浅色 + 深字"，深色主题用"深色 + 浅字"。
            // 深色侧把底压到 n900 再掺 0.72 的 700 号色 —— 之前掺 800/0.55 出来是灰扑扑的，
            // 三张卡几乎一个颜色（真机截图确认），失去"三色"的意义。
            val fills = if (night) {
                intArrayOf(mix(n900, a700, 0.72f), mix(n900, b700, 0.72f), mix(n900, c700, 0.72f))
            } else {
                intArrayOf(mix(n50, a100, 0.92f), mix(n50, b100, 0.92f), mix(n50, c100, 0.92f))
            }
            val onColors = if (night) {
                intArrayOf(a100, b100, c100)
            } else {
                intArrayOf(a900, b900, c900)
            }
            val onDim = onColors.map { withAlpha(it, 0.66f) }.toIntArray()

            return if (night) {
                WidgetPalette(
                    dark = true,
                    style = style,
                    // 深色玻璃必须压得住：0.52 的白灰纱在亮壁纸上平均亮度能到 110+，
                    // 白字的对比度只有 3:1 左右，看起来"糊"。用 n900 打底 + 0.62 不透明度，
                    // 壁纸的色相还在，但字立得起来（真机截图对比过）。
                    glassTop = withAlpha(mix(n900, a700, 0.18f), 0.62f),
                    glassBottom = withAlpha(mix(n1000, a900, 0.14f), 0.54f),
                    stroke = withAlpha(Color.WHITE, 0.17f),
                    textPrimary = n50,
                    textSecondary = withAlpha(n200, 0.76f),
                    textTertiary = withAlpha(n300, 0.58f),
                    accent = a200,
                    solidFills = fills,
                    onSolid = onColors,
                    onSolidDim = onDim,
                )
            } else {
                WidgetPalette(
                    dark = false,
                    style = style,
                    glassTop = withAlpha(mix(Color.WHITE, a100, 0.10f), 0.62f),
                    glassBottom = withAlpha(mix(n100, a100, 0.14f), 0.44f),
                    stroke = withAlpha(Color.BLACK, 0.10f),
                    textPrimary = n900,
                    textSecondary = withAlpha(n800, 0.72f),
                    textTertiary = withAlpha(n700, 0.56f),
                    accent = a600,
                    solidFills = fills,
                    onSolid = onColors,
                    onSolidDim = onDim,
                )
            }
        }

        private fun color(ctx: Context, resId: Int, fallback: Int): Int =
            runCatching { ctx.getColor(resId) }.getOrDefault(fallback)

        /** 线性混合：f=0 取 a，f=1 取 b */
        fun mix(a: Int, b: Int, f: Float): Int {
            val t = f.coerceIn(0f, 1f)
            return Color.rgb(
                (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
                (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
                (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
            )
        }

        fun withAlpha(argb: Int, alpha: Float): Int =
            (argb and 0x00FFFFFF) or
                ((255f * alpha.coerceIn(0f, 1f)).toInt().coerceIn(0, 255) shl 24)
    }
}
