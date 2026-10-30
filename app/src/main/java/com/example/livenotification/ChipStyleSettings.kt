package com.example.livenotification

import android.content.Context
import com.example.livenotification.island.config.ConfigStore
import com.example.livenotification.island.config.IslandConfig

/**
 * 状态芯片（promoted chip）的样式与长度设置。
 *
 * ============ 为什么长度只能在**发通知时**决定 ============
 *
 * 状态栏那条 chip 的宽度几乎完全由文字决定（图标 + 内边距是系统常量），
 * 而文字来自我们 `setShortCriticalText()` / `setContentTitle()` 的内容。
 * A17 的 chip 是 Compose 实现的，从 SystemUI 侧去改它的测量参数要 hook
 * 一堆 Compose 内部类 —— 风险远大于收益。
 *
 * 所以「长度可控」落在**数据源头**：在这里按用户设的字数上限截断，
 * chip 自然就短了，也不会把旁边的时间/信号挤掉。
 *
 * 样式（圆角/字号/暗度）则由 CardRestyle 在 SystemUI 侧作用于**展开卡**，
 * 走配置快照同步（见 IslandConfig.KEY_CHIP_*）。
 */
object ChipStyleSettings {

    /** 芯片文字最多几个字（0 = 不限） */
    fun textMax(context: Context): Int =
        ConfigStore.getInt(
            context,
            IslandConfig.KEY_CHIP_TEXT_MAX,
            IslandConfig.DEF_CHIP_TEXT_MAX
        ).coerceIn(0, 40)

    fun cornerDp(context: Context): Int =
        ConfigStore.getInt(
            context,
            IslandConfig.KEY_CHIP_CORNER_DP,
            IslandConfig.DEF_CHIP_CORNER_DP
        ).coerceIn(0, 44)

    fun titleSp(context: Context): Int =
        ConfigStore.getInt(
            context,
            IslandConfig.KEY_CHIP_TITLE_SP,
            IslandConfig.DEF_CHIP_TITLE_SP
        ).coerceIn(12, 26)

    fun darkPercent(context: Context): Int =
        ConfigStore.getInt(
            context,
            IslandConfig.KEY_CHIP_DARK,
            IslandConfig.DEF_CHIP_DARK
        ).coerceIn(0, 100)

    // ---------------- 写入（设置界面用） ----------------

    fun setTextMax(context: Context, v: Int) {
        ConfigStore.putInt(context, IslandConfig.KEY_CHIP_TEXT_MAX, v.coerceIn(0, 40))
    }

    fun setCornerDp(context: Context, v: Int) {
        ConfigStore.putInt(context, IslandConfig.KEY_CHIP_CORNER_DP, v.coerceIn(0, 44))
    }

    fun setTitleSp(context: Context, v: Int) {
        ConfigStore.putInt(context, IslandConfig.KEY_CHIP_TITLE_SP, v.coerceIn(12, 26))
    }

    fun setDarkPercent(context: Context, v: Int) {
        ConfigStore.putInt(context, IslandConfig.KEY_CHIP_DARK, v.coerceIn(0, 100))
    }

    /**
     * 按用户设的字数上限截断芯片文字。
     *
     * 中文按**字**算、拉丁按**字符**算 —— 状态栏 chip 高度只有一行，
     * 宽度是这两种单位里更吃紧的那种，按字符截断已经足够收敛。
     * 截断后补 `…`，让用户知道后面还有内容。
     */
    fun limit(context: Context, text: String): String {
        val max = textMax(context)
        if (max <= 0 || text.length <= max) return text
        return text.take(max) + "…"
    }
}
