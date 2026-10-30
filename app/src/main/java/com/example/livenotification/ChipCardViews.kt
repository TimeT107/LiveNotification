package com.example.livenotification

import android.app.Notification
import android.content.Context

/**
 * 一条实时通知卡片要显示的内容（**业务色板 + 实验台的快捷数据类**）。
 *
 * 真实通知现在不再直接用它渲染 —— 五套业务各自在发通知时写 [ChipCardSpec]
 * 三段式字段，由 SystemUI 侧的 `ChipReplaceHook` 统一渲染。
 * 这里保留是为了给各业务一个统一的强调色来源，以及给实验台一个短手写法
 * （见 [toSpec]）。
 */
data class ChipCard(
    /** 左侧徽章里的图标（仅实验台使用，真实通知的徽章取通知自己的 smallIcon） */
    val iconRes: Int,
    /** 主标题：车次 / 快递件数 / 验证码来源 */
    val title: String,
    /** 标题右侧的短标签：座位、航站楼、取件码，可为空 */
    val tag: String = "",
    /** 副标题：路线、状态 */
    val subtitle: String = "",
    /** 最右侧：时间或倒计时 */
    val trailing: String = "",
    /** 0..100，传负数表示这条不该有进度条 */
    val progress: Int = -1,
    /** 底部左：补充说明 */
    val footLeft: String = "",
    /** 底部右：次要信息 */
    val footRight: String = "",
    /** 徽章底色，用来区分通知类型 */
    val accent: Int = 0xFF3E6FB0.toInt(),
) {
    /**
     * 转成三段式数据：标题→leading、副标题→核心、脚注→底部。
     *
     * 实验台用它把老式的扁平字段接到新布局上，省得再维护一份演示数据。
     */
    fun toSpec(): ChipCardSpec = ChipCardSpec(
        lead = title,
        leadSub = tag,
        time = trailing,
        core = subtitle,
        footLeft = footLeft,
        footRight = footRight,
        progress = progress,
        accent = accent,
        center = ChipCenterStyle.GRAPHIC,
        trailing = if (progress >= 0) ChipTrailingStyle.PROGRESS else ChipTrailingStyle.TEXTS,
    )

    companion object {
        val TRAIN = 0xFF3E6FB0.toInt()
        val FLIGHT = 0xFF2F7D77.toInt()
        val EXPRESS = 0xFFC4763A.toInt()
        val VERIFY = 0xFF6B5B95.toInt()
        val FLASHLIGHT = 0xFFB8891F.toInt()

        /** 上课提醒：和上面几个业务色保持同一明度区间，避免在深色底上过亮 */
        val COURSE = 0xFF5A6B8C.toInt()
    }
}

/**
 * 把卡片数据挂到通知上。
 *
 * ============ 为什么不设自定义视图了 ============
 * 早期版本在这里 `setCustomContentView / setCustomBigContentView /
 * setCustomHeadsUpContentView` 三份都挂。但 AOSP 里只要通知带了自定义视图，
 * `containsCustomViews()` 就成立 → 系统收回 `FLAG_PROMOTED_ONGOING` 资格 →
 * 状态栏 chip 直接消失，「点 chip 展开」这个入口本身就不存在了。
 *
 * 所以现在只写 extras：通知保持纯系统模板（chip 正常出现），样式由
 * `CHIP.VIEW.CONTENT_REPLACE`（CardSwap）在 SystemUI 侧替换，那里不受这条限制。
 */
object ChipCardViews {

    /** 把卡片挂到通知的 extras 上（不碰 contentView） */
    fun attach(builder: Notification.Builder, context: Context, card: ChipCard) {
        builder.addExtras(ChipCardExtras.toBundle(card.toSpec()))
    }

    /** 直接挂三段式数据，给已经不经过 [ChipCard] 的调用方用 */
    fun attach(builder: Notification.Builder, spec: ChipCardSpec) {
        ChipCardExtras.attach(builder, spec)
    }
}
