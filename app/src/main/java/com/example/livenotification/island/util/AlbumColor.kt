package com.example.livenotification.island.util

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.app.WallpaperColors

/**
 * 从**专辑封面**里取一个强调色。
 *
 * ============ 2026-10-30：对齐系统媒体控件的取色 ============
 *
 * 用户反馈："对专辑封面的莫奈取色有问题，系统自带的媒体控件取得的色不一样。"
 *
 * 反编译真机 SystemUI（E:\ROM\work\sysui_full）确认，系统媒体卡片的配色链路：
 *
 *   MediaControlPanel:
 *     WallpaperColors.fromDrawable(专辑封面 Icon)
 *       → com.android.systemui.monet.ColorScheme(wallpaperColors, dark, style=6)
 *       → scheme.primary / background / onSurface ...
 *
 * 即系统把**封面当壁纸**做 Material You 取色（WallpaperColors 内部走
 * ColorCutQuantizer 中位切分量化），再用量化出的主色做莫奈种子。
 *
 * 应用进程拿不到 SystemUI 私有的 libmonet ColorScheme，但可以走**同一个
 * 入口**：`WallpaperColors.fromDrawable()` —— 量化结果与系统同源（同一
 * 中位切分算法、同一缩放尺寸），再取 `getPrimaryColor()`（正是系统莫奈
 * 种子的来源），色调即与系统媒体控件一致。
 *
 * 布尔/灰阶封面（WallpaperColors 三个色都近似）→ 回退旧的逐像素打分。
 */
object AlbumColor {

    fun accent(bitmap: Bitmap?): Int? {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return null

        // ============ 首选：系统同源取色（WallpaperColors.fromDrawable） ============
        // fromDrawable 内部会把 drawable 缩到约 112×112 再中位切分量化，
        // 与系统媒体控件完全同一条路径（系统传的也是封面的 Icon drawable）。
        runCatching {
            val drawable = BitmapDrawable(null, bitmap)
            val wc = WallpaperColors.fromDrawable(drawable)
            val primary = wc.primaryColor.toArgb()
            // 近白/近黑的种子色不能直接当强调色（播放键实心圆会"消失"在
            // 背景里），这类封面回退旧打分。系统媒体控件有 tonal palette
            // 兜底，我们没有 libmonet，只能这样近似。
            val r = (primary shr 16) and 0xFF
            val g = (primary shr 8) and 0xFF
            val b = primary and 0xFF
            val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            if (primary != 0 && luma in 0.10f..0.90f) return primary
        }

        // ============ 回退：旧的逐像素打分 ============
        return legacyAccent(bitmap)
    }

    /** 旧版取色：缩到 24×24 逐像素打分（饱和度高且亮度居中者优先） */
    private fun legacyAccent(bitmap: Bitmap): Int? = runCatching {
        val w = 24
        val h = 24
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        // 只回收我们自己创建的那张（createScaledBitmap 在尺寸相同时会返回原图）
        if (small !== bitmap) small.recycle()

        var best = px[0]
        var bestScore = -1f
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        for (c in px) {
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            sumR += r
            sumG += g
            sumB += b

            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            val midness = 1f - kotlin.math.abs(luma - 0.55f) * 2f
            val score = sat * 2f + midness
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }

        // 灰阶封面（打分上不去）→ 用平均色兜底，至少与封面同调
        if (bestScore <= 0.25f) {
            val n = px.size
            Color.rgb((sumR / n).toInt(), (sumG / n).toInt(), (sumB / n).toInt())
        } else {
            Color.rgb(Color.red(best), Color.green(best), Color.blue(best))
        }
    }.getOrNull()

    /**
     * 由强调色推出一个**面（surface）色**，用于小岛背景。
     *
     * ============ 为什么不能直接用强调色当背景 ============
     *
     * 真机事故：小岛背景和播放键**都用同一个强调色**时，播放键的实心圆
     * 与背景完全同色 → **按钮"消失"了**，只剩中间的白色三角。
     *
     * 所以必须分出层次（Material 的 surface / container 两级就是这个道理）：
     *   · 背景 = **降饱和 + 压暗**的"面色"
     *   · 按钮 = **原样鲜艳**的强调色 → 在面色上自然凸显
     *
     * 做法刻意保持简单（向灰度混合 + 按比例压暗），不引入 HSL 往返：
     * 在"保持色相、拉开明度/饱和差"这件事上已经够用，且开销可以忽略。
     */
    fun surface(accent: Int, desaturate: Float = 0.35f, darken: Float = 0.62f): Int {
        // ⚠️ 这里**不用** android.graphics.Color.red/green/blue/rgb ——
        //   它们在 JVM 单测里是 "not mocked"（会抛 RuntimeException），
        //   而这个函数被 ImmersivePalette 的纯计算单测直接调用。
        //   位运算等价且没有 Android 依赖。
        val r = (accent shr 16) and 0xFF
        val g = (accent shr 8) and 0xFF
        val b = accent and 0xFF
        val gray = (0.299f * r + 0.587f * g + 0.114f * b).toInt()
        fun mix(v: Int) = ((v * (1f - desaturate) + gray * desaturate) * darken)
            .toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (mix(r) shl 16) or (mix(g) shl 8) or mix(b)
    }
}
