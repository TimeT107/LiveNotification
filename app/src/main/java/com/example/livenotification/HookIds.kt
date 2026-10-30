package com.example.livenotification

/**
 * SystemUI hook 落点的唯一命名表。
 *
 * ============ 为什么要有这个文件 ============
 * 本模块在 `com.android.systemui` 进程里挂了 20 余处 hook，分散在
 * [com.example.livenotification.island]、[com.example.livenotification.lockwidgets]、
 * [com.example.livenotification.chip] 三个子包，落点大量重叠（同一个方法上常挂着两三份回调），
 * 类名又长又容易记错。这里给每个落点一个稳定 ID + 一个短名，作为
 * 「讨论 / 日志排查 / 重构」的共同词汇。
 *
 * 完整落点表（含完整类名、参数、危险度、重复挂载统计）见 `tools/HOOK_MAP.md`。
 * **新增、删除、迁移任何 hook，都要同时改这两处。**
 *
 * ============ 命名规则 [域].[阶段].[动作] ============
 * 域：`CORE` 共享基础 / `ISLAND` 锁屏岛 / `LW` 锁屏小组件 / `CHIP` 实时通知样式 / `BUBBLE` 气泡
 * 阶段：`INFRA` 运行环境 / `ENTRY` 数据与资格 / `HOST` 宿主容器 / `VIEW` 视图层 /
 *       `STATE` 状态来源 / `DEBUG` 临时探针
 * 动作：`CTX` / `MOUNT` / `FALLBACK` / `OBSERVE` / `DETECT` / `REPLACE` / `MUTATE` / `GUARD` / `GATE`
 *
 * 动作后缀越大越危险：`OBSERVE` 只读，`REPLACE` / `MUTATE` 会改系统行为。
 * 排查故障时先关掉 `REPLACE` / `MUTATE` 这两个，再看是不是其他 hook 的问题。
 */
object HookIds {

    // ================================================================
    // CORE —— 跨模块共享的注入基础设施
    // ================================================================

    /** 拿 SystemUI 的 Application Context。**当前被 4 个模块各挂一份** */
    const val CORE_INFRA_APP_CTX = "CORE.INFRA.APP_CTX"

    /**
     * 全局视图 attach 总线。**当前被 3 处各挂一份**（island 主注入 / island Bubbles 探针 / LW 注入）。
     * 每个 View 挂载都要进 3 次回调，是所有 hook 里最热的一条路径。
     */
    const val CORE_INFRA_VIEW_ATTACH = "CORE.INFRA.VIEW_ATTACH"

    // ================================================================
    // CHIP —— 实时通知（Live Update / promoted 通知）样式改造
    // ================================================================

    /** 拿 Context，并建出模块 Context（供 SystemUI 进程 inflate 模块布局） */
    const val CHIP_INFRA_APP_CTX = "CHIP.INFRA.APP_CTX"

    /** 观察点 chip 后通知是否真的进入 HU / pinned */
    const val CHIP_ENTRY_HU_UPDATE = "CHIP.ENTRY.HU_UPDATE"

    /** 观察 pin 状态翻转（「chip 被点击」的旁证） */
    const val CHIP_ENTRY_HU_PIN = "CHIP.ENTRY.HU_PIN"

    /** chip 点击的 flow collector 入口。Kotlin 合成类名，跨版本易变 */
    const val CHIP_ENTRY_CHIP_CLICK = "CHIP.ENTRY.CHIP_CLICK"

    /** 每条通知构造时 dump flags，判 FLAG_PROMOTED_ONGOING(0x40000) 资格 */
    const val CHIP_ENTRY_PROMOTED_FLAG = "CHIP.ENTRY.PROMOTED_FLAG"

    /** 观察展开 / 收起的时机与来源 */
    const val CHIP_VIEW_EXPANSION = "CHIP.VIEW.EXPANSION"

    /** dump 到底哪个 content setter 收到真实视图（CardSwap 的落点就是它试出来的） */
    const val CHIP_VIEW_CONTENT_OBSERVE = "CHIP.VIEW.CONTENT_OBSERVE"

    /**
     * 短名 `CardSwap`。**改样式**：把 promoted 通知的内容卡换成模块自绘卡。
     *
     * 落点：`NotificationContentView#setContractedChild` / `#setExpandedChild` 的 before。
     * 受 `chip_replace.json` 开关控制；与 [CHIP_VIEW_TEMPLATE_MUTATE] **互斥**。
     */
    const val CHIP_VIEW_CONTENT_REPLACE = "CHIP.VIEW.CONTENT_REPLACE"

    /**
     * 短名 `CardRestyle`。**改样式**：在系统 promoted 模板上就地改造
     * （背景 / 封面 / 标题 / 媒体控制行），不替换 View。
     *
     * 入口借 [CORE_INFRA_VIEW_ATTACH] 分流，实际改造在
     * `ChipCardRestyler#ensure/update`，700ms ticker 幂等重跑。
     */
    const val CHIP_VIEW_TEMPLATE_MUTATE = "CHIP.VIEW.TEMPLATE_MUTATE"

    /** 非 hook，只是一条判定：这条 row 是不是 A17 进度模板（树里能找到 `tag="progress"` 即命中） */
    const val CHIP_VIEW_ROW_DETECT = "CHIP.VIEW.ROW_DETECT"

    // ================================================================
    // ISLAND —— 锁屏岛
    // ================================================================

    const val ISLAND_INFRA_APP_CTX = "ISLAND.INFRA.APP_CTX"

    /** 用 id / 类型匹配识别锁屏根布局（最稳的识别路径） */
    const val ISLAND_INFRA_VIEW_ATTACH = "ISLAND.INFRA.VIEW_ATTACH"

    /** **核心**：把自绘岛挂进锁屏根布局 */
    const val ISLAND_HOST_KEYGUARD_ROOT = "ISLAND.HOST.KEYGUARD_ROOT"

    /** 兜底：从 NotificationShadeWindowView 按 id 反复找根布局 */
    const val ISLAND_HOST_SHADE_FALLBACK = "ISLAND.HOST.SHADE_FALLBACK"

    /** 状态来源：StatusBarState + doze 渐变值 */
    const val ISLAND_STATE_BAR_STATE = "ISLAND.STATE.BAR_STATE"

    /** 读 mShowing / mOccluded */
    const val ISLAND_STATE_KEYGUARD_STATE = "ISLAND.STATE.KEYGUARD_STATE"

    /** 亮灭屏 */
    const val ISLAND_STATE_SCREEN_ON = "ISLAND.STATE.SCREEN_ON"

    /** 覆盖层门禁：微件界面 / 通知栏 / PIN 键盘出现时岛让路 */
    const val ISLAND_STATE_HUB_GATE = "ISLAND.STATE.HUB_GATE"

    /** 崩溃兜底：CentralSurfaces 未就绪时拦下 Doze 状态切换 */
    const val ISLAND_STATE_DOZE_GUARD = "ISLAND.STATE.DOZE_GUARD"

    /** 临时探针：dump「点 chip 弹出的卡」的视图树。样式确定后可删 */
    const val ISLAND_DEBUG_SHADE_TREE = "ISLAND.DEBUG.SHADE_TREE"

    // ================================================================
    // LW —— 锁屏小组件
    // ================================================================

    const val LW_INFRA_APP_CTX = "LW.INFRA.APP_CTX"

    /** 按 id 认锁屏根布局并挂小组件 */
    const val LW_INFRA_VIEW_ATTACH = "LW.INFRA.VIEW_ATTACH"

    /** 兜底：attach 后多轮重试（300/900/2000/4000ms） */
    const val LW_HOST_SHADE_FALLBACK = "LW.HOST.SHADE_FALLBACK"

    /** 让路门禁（读 GlanceableHubContainerController 的 public 字段） */
    const val LW_STATE_HUB_GATE = "LW.STATE.HUB_GATE"

    const val LW_STATE_BAR_STATE = "LW.STATE.BAR_STATE"

    const val LW_STATE_KEYGUARD_STATE = "LW.STATE.KEYGUARD_STATE"

    // ================================================================
    // 短名 ↔ ID（口头讨论 / commit message / grep 用）
    // ================================================================

    /**
     * 短名映射。日志里按短名 grep 比按 `CHIP.VIEW.CONTENT_REPLACE` 更省事，
     * 所以短名是刻意保持「一个单词、能当类名用」的。
     */
    val SHORT_NAMES: Map<String, String> = linkedMapOf(
        CORE_INFRA_APP_CTX to "AppCtx",
        CORE_INFRA_VIEW_ATTACH to "ViewAttachHub",
        CHIP_INFRA_APP_CTX to "ChipCtx",
        CHIP_ENTRY_HU_UPDATE to "HuUpdateProbe",
        CHIP_ENTRY_HU_PIN to "HuPinProbe",
        CHIP_ENTRY_CHIP_CLICK to "ChipClickProbe",
        CHIP_ENTRY_PROMOTED_FLAG to "PromotedProbe",
        CHIP_VIEW_EXPANSION to "RowExpansionProbe",
        CHIP_VIEW_CONTENT_OBSERVE to "ContentProbe",
        CHIP_VIEW_CONTENT_REPLACE to "CardSwap",
        CHIP_VIEW_TEMPLATE_MUTATE to "CardRestyle",
        CHIP_VIEW_ROW_DETECT to "RowDetect",
        ISLAND_INFRA_APP_CTX to "IslandCtx",
        ISLAND_INFRA_VIEW_ATTACH to "IslandViewAttach",
        ISLAND_HOST_KEYGUARD_ROOT to "IslandMount",
        ISLAND_HOST_SHADE_FALLBACK to "IslandMountFallback",
        ISLAND_STATE_BAR_STATE to "BarState",
        ISLAND_STATE_KEYGUARD_STATE to "KeyguardState",
        ISLAND_STATE_SCREEN_ON to "ScreenOn",
        ISLAND_STATE_HUB_GATE to "HubGate",
        ISLAND_STATE_DOZE_GUARD to "DozeGuard",
        ISLAND_DEBUG_SHADE_TREE to "ShadeTreeDump",
        LW_INFRA_APP_CTX to "WidgetCtx",
        LW_INFRA_VIEW_ATTACH to "WidgetMount",
        LW_HOST_SHADE_FALLBACK to "WidgetMountFallback",
        LW_STATE_HUB_GATE to "WidgetHubGate",
        LW_STATE_BAR_STATE to "WidgetBarState",
        LW_STATE_KEYGUARD_STATE to "WidgetKeyguardState",
    )

    /** `CHIP.VIEW.CONTENT_REPLACE` → `CardSwap`；查不到时原样返回，日志不会因此丢信息 */
    fun short(id: String): String = SHORT_NAMES[id] ?: id

    /** 日志前缀：`[CardSwap] ...`，让 ADB 日志能直接按短名 grep */
    fun tag(id: String): String = "[${short(id)}]"
}
