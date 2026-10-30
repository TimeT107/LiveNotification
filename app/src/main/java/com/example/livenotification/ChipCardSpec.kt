package com.example.livenotification

import android.app.Notification
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle

/**
 * 展开卡「核心区」的排布方式（对应流体云 `center` 的 category）。
 *
 * 只保留渲染上真正有差异的三种，其余 category 在视觉上都能被这三种覆盖：
 *  - [GRAPHIC] 左侧图形区（封面/大图标）+ 右侧信息区，最通用
 *  - [MIRROR] 左右对称文本，用于行程这类「出发 ⇄ 到达」场景
 *  - [TEXT] 纯文本强调（验证码这类没有图形也没有对称关系）
 */
enum class ChipCenterStyle {
    GRAPHIC, MIRROR, TEXT
}

/**
 * 展开卡「底部区」的排布方式（对应流体云 `trailing` 的 category）。
 */
enum class ChipTrailingStyle {
    /** 底部整段不显示 */
    NONE,

    /** 进度条 + 左右脚注 */
    PROGRESS,

    /** 只有左右两段文本 */
    TEXTS,

    /** 只有按钮（当前渲染为一个主按钮，即 [ChipCardSpec.action]） */
    BUTTONS,

    /** 进度条 + 脚注 + 按钮，即流体云的 diff-element */
    MIXED
}

/**
 * 一条实时通知在展开态要显示的全部内容，按流体云 `expanded` 的三段组织。
 *
 * ```
 * ┌──────────────────────────────────────────┐
 * │ [徽章] lead              leadSub   time  │  ← leading  顶部信息
 * ├──────────────────────────────────────────┤
 * │ ┌────┐  core（核心文本，字号最大）        │  ← center   核心信息
 * │ │art │  line2                             │
 * │ └────┘  line3                    [action]│
 * ├──────────────────────────────────────────┤
 * │ ▓▓▓▓▓▓▓░░░░░░░░░  footLeft    footRight  │  ← trailing 底部信息
 * └──────────────────────────────────────────┘
 * ```
 *
 * 字段全部可空/可省：渲染侧按「有内容就显示、没有就整块隐藏」处理，
 * 这样五个业务共用同一套排版，只是填的字段数不同。
 *
 * ============ 为什么要走 extras ============
 * 通知本身必须保持「纯系统模板」（不能 setCustomContentView），否则
 * `containsCustomViews()` 成立 → 系统收回 promoted 资格 → 状态栏 chip 直接消失。
 * 所以样式只能在 SystemUI 侧由 hook 替换，而 hook 拿不到本 App 的对象，
 * 只能从 `StatusBarNotification.notification.extras` 里读 —— extras 就是那条唯一的接缝。
 */
data class ChipCardSpec(
    // ---------------- leading：顶部一行 ----------------

    /** 顶部主文本，一般是业务标识：车次 / 驿站名 / 验证码来源 */
    val lead: String = "",

    /** 顶部辅助文本，紧跟主文本之后：候车厅 / 取件口 / 状态 */
    val leadSub: String = "",

    /** 顶部最右侧：时刻、倒计时、短标签 */
    val time: String = "",

    // ---------------- center：核心区 ----------------

    /** 核心文本（对应流体云 B1*），字号最大、字重最重 */
    val core: String = "",

    /** 信息区第二行 */
    val line2: String = "",

    /** 信息区第三行。规范里信息区**最多三行**，这里也就不给第四个字段 */
    val line3: String = "",

    /** [ChipCenterStyle.MIRROR] 时左侧主文本下方的辅助行 */
    val mirrorLeftSub: String = "",

    /** [ChipCenterStyle.MIRROR] 时右侧主文本下方的辅助行 */
    val mirrorRightSub: String = "",

    /** 图形区图片（音乐封面、快递大图）。与 [action] **互斥**，详见 [ChipCenterStyle.GRAPHIC] */
    val art: Bitmap? = null,

    /** 操作区按钮文字。与 [art] 互斥：有图形就不给按钮，符合流体云「二者仅可使用一个」 */
    val action: String = "",

    // ---------------- trailing：底部一行 ----------------

    /** 底部左：补充说明 */
    val footLeft: String = "",

    /** 底部右：次要信息 */
    val footRight: String = "",

    /** 0..100，负数表示这条不显示进度 */
    val progress: Int = -1,

    // ---------------- 样式 ----------------

    /** 强调色：徽章底色 + 核心文本颜色 */
    val accent: Int = 0xFF3E6FB0.toInt(),

    val center: ChipCenterStyle = ChipCenterStyle.GRAPHIC,

    val trailing: ChipTrailingStyle = ChipTrailingStyle.PROGRESS,

    /**
     * 豁免标记：带这个标记的通知**不参与自绘替换**，保留系统模板。
     *
     * 音乐通知用它 —— 音乐走的是另一套专属效果
     * （`CHIP.VIEW.TEMPLATE_MUTATE` / CardRestyle 在系统模板上就地改造），
     * 一旦被自绘卡顶掉，系统模板根就没了，CardRestyle 会静默失效。
     */
    val exempt: Boolean = false,
)

/**
 * [ChipCardSpec] 与 `Notification.extras` 之间的编解码。
 *
 * 只放基本类型 + 一个 Bitmap，避免 Parcel 体积超限（通知 extras 走 Binder，
 * 超过 1MB 会直接 TransactionTooLargeException 把发送方打崩）。
 */
object ChipCardExtras {

    /** 所有 key 统一前缀，方便在 dumpsys notification 里一眼认出是自己的 */
    private const val PREFIX = "ln.chip."

    private const val K_LEAD = PREFIX + "lead"
    private const val K_LEAD_SUB = PREFIX + "leadSub"
    private const val K_TIME = PREFIX + "time"
    private const val K_CORE = PREFIX + "core"
    private const val K_LINE2 = PREFIX + "line2"
    private const val K_LINE3 = PREFIX + "line3"
    private const val K_MIRROR_LEFT_SUB = PREFIX + "mirrorLeftSub"
    private const val K_MIRROR_RIGHT_SUB = PREFIX + "mirrorRightSub"
    private const val K_ART = PREFIX + "art"
    private const val K_ACTION = PREFIX + "action"
    private const val K_FOOT_LEFT = PREFIX + "footLeft"
    private const val K_FOOT_RIGHT = PREFIX + "footRight"
    private const val K_PROGRESS = PREFIX + "progress"
    private const val K_ACCENT = PREFIX + "accent"
    private const val K_CENTER = PREFIX + "center"
    private const val K_TRAILING = PREFIX + "trailing"
    private const val K_EXEMPT = PREFIX + "exempt"

    /** 图形区图片允许的最大边长（px）。超过就缩放，避免把通知拖成超大 Parcel */
    private const val MAX_ART_PX = 220

    // ------------------------------------------------------------------ 写

    /**
     * 把卡片数据挂到通知上。
     *
     * 用 `addExtras` 而不是 `setExtras`：后者会整体覆盖，把 Style 或系统自己
     * 塞进去的 extras 一起干掉。
     */
    fun attach(builder: Notification.Builder, spec: ChipCardSpec) {
        builder.addExtras(toBundle(spec))
    }

    /**
     * 只打豁免标记，不写任何卡片字段。
     *
     * 给音乐通知用：它要走另一套专属效果（CardRestyle 在系统模板上就地改造），
     * 一旦被自绘卡替换，系统模板根就没了，那道效果会静默失效。
     */
    fun markExempt(builder: Notification.Builder) {
        builder.addExtras(Bundle().apply { putBoolean(K_EXEMPT, true) })
    }

    fun toBundle(spec: ChipCardSpec): Bundle = Bundle().apply {        putString(K_LEAD, spec.lead)
        putString(K_LEAD_SUB, spec.leadSub)
        putString(K_TIME, spec.time)
        putString(K_CORE, spec.core)
        putString(K_LINE2, spec.line2)
        putString(K_LINE3, spec.line3)
        putString(K_MIRROR_LEFT_SUB, spec.mirrorLeftSub)
        putString(K_MIRROR_RIGHT_SUB, spec.mirrorRightSub)
        putString(K_ACTION, spec.action)
        putString(K_FOOT_LEFT, spec.footLeft)
        putString(K_FOOT_RIGHT, spec.footRight)
        putInt(K_PROGRESS, spec.progress)
        putInt(K_ACCENT, spec.accent)
        putString(K_CENTER, spec.center.name)
        putString(K_TRAILING, spec.trailing.name)
        putBoolean(K_EXEMPT, spec.exempt)

        val art = spec.art?.let { downscale(it) }
        if (art != null) putParcelable(K_ART, art)
    }

    // ------------------------------------------------------------------ 读

    /**
     * 从通知 extras 里还原卡片数据。
     *
     * 返回 null 表示「这条通知没有按三段式描述自己」——第三方应用的普通通知
     * 都会是 null，渲染侧要走通用降级布局。
     */
    fun read(extras: Bundle?): ChipCardSpec? {
        if (extras == null) return null
        // 只要有一个业务字段就算有描述；exempt 单独出现也算（它要拦住替换）
        val hasAny = extras.containsKey(K_LEAD) ||
            extras.containsKey(K_CORE) ||
            extras.containsKey(K_LINE2) ||
            extras.containsKey(K_ACTION) ||
            extras.containsKey(K_FOOT_LEFT) ||
            extras.containsKey(K_EXEMPT)
        if (!hasAny) return null

        return ChipCardSpec(
            lead = extras.getString(K_LEAD).orEmpty(),
            leadSub = extras.getString(K_LEAD_SUB).orEmpty(),
            time = extras.getString(K_TIME).orEmpty(),
            core = extras.getString(K_CORE).orEmpty(),
            line2 = extras.getString(K_LINE2).orEmpty(),
            line3 = extras.getString(K_LINE3).orEmpty(),
            mirrorLeftSub = extras.getString(K_MIRROR_LEFT_SUB).orEmpty(),
            mirrorRightSub = extras.getString(K_MIRROR_RIGHT_SUB).orEmpty(),
            art = readBitmap(extras),
            action = extras.getString(K_ACTION).orEmpty(),
            footLeft = extras.getString(K_FOOT_LEFT).orEmpty(),
            footRight = extras.getString(K_FOOT_RIGHT).orEmpty(),
            progress = extras.getInt(K_PROGRESS, -1),
            accent = extras.getInt(K_ACCENT, 0xFF3E6FB0.toInt()),
            center = enumOrDefault(extras.getString(K_CENTER), ChipCenterStyle.GRAPHIC),
            trailing = enumOrDefault(extras.getString(K_TRAILING), ChipTrailingStyle.PROGRESS),
            exempt = extras.getBoolean(K_EXEMPT, false),
        )
    }

    /** 这条通知是否要求「别动我」 */
    fun isExempt(extras: Bundle?): Boolean =
        extras?.getBoolean(K_EXEMPT, false) ?: false

    // ------------------------------------------------------------------ 工具

    private fun readBitmap(extras: Bundle): Bitmap? = runCatching {
        @Suppress("DEPRECATION")
        extras.getParcelable(K_ART) as? Bitmap
    }.getOrNull()

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T {
        if (name.isNullOrBlank()) return default
        return runCatching { enumValueOf<T>(name) }.getOrDefault(default)
    }

    /** 缩小到 [MAX_ART_PX] 以内，按住 Parcel 体积 */
    private fun downscale(src: Bitmap): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= MAX_ART_PX) return src
        val ratio = MAX_ART_PX.toFloat() / maxSide
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(src, w, h, true) }.getOrDefault(src)
    }

    /** 调试用：把 extras 里的卡片字段 dump 成一行，方便 logcat 对字段 */
    fun dump(extras: Bundle?): String {
        val spec = read(extras) ?: return "no-chip-spec"
        return buildString {
            append("lead=").append(spec.lead)
            append(" core=").append(spec.core)
            append(" center=").append(spec.center)
            append(" trailing=").append(spec.trailing)
            append(" progress=").append(spec.progress)
            append(" art=").append(spec.art != null)
            append(" exempt=").append(spec.exempt)
            if (Build.VERSION.SDK_INT >= 33) append(" sdk=").append(Build.VERSION.SDK_INT)
        }
    }
}
