package com.example.livenotification.lockwidgets

/**
 * 可见性门禁：小组件什么时候该显示。
 *
 * ============ 为什么不用「镜像 alpha」猜 ============
 *
 * 第一版是跟着锁屏根布局的 alpha 走，问题是锁屏的淡出由 Scene 转场驱动，
 * 有时 alpha 并没有落在 KeyguardRootView 上 —— 结果下拉通知栏时组件还浮在模糊背景上。
 * 这个项目（锁屏岛）已经把真实信号源验过了，这里直接用同一套：
 *  - GlanceableHubContainerController：shadeShowing / anyBouncerShowing / hubShowing
 *  - StatusBarStateControllerImpl：doze 渐变值、mIsDozing
 *  - KeyguardStateControllerImpl：mShowing / mOccluded / update(screenOn)
 */
class WidgetGate {

    @Volatile var keyguardShowing: Boolean = true
    @Volatile var keyguardOccluded: Boolean = false
    @Volatile var screenOn: Boolean = true
    @Volatile var dozing: Boolean = false
    @Volatile var shadeShowing: Boolean = false
    @Volatile var bouncerShowing: Boolean = false
    @Volatile var hubShowing: Boolean = false
    @Volatile var statusBarState: Int = 1

    /** 状态变化时通知宿主重新评估可见性（由 hook 层接线） */
    @Volatile var onChange: (() -> Unit)? = null

    /**
     * 覆盖层状态探针：由 hook 层注入，读 GlanceableHubContainerController 的三个 bool 字段。
     * 那三个字段是 SystemUI 自己改的，没有回调可挂，所以由宿主按帧轮询（限频 300ms）。
     */
    @Volatile var overlayProbe: (() -> Unit)? = null

    fun pollOverlayState() {
        overlayProbe?.invoke()
    }

    fun shouldShow(): Boolean =
        screenOn && !dozing && keyguardShowing && !keyguardOccluded &&
            !shadeShowing && !bouncerShowing && !hubShowing

    fun notifyChanged() {
        onChange?.invoke()
    }

    fun describe(): String =
        "show=${shouldShow()} keyguard=$keyguardShowing occluded=$keyguardOccluded " +
            "screenOn=$screenOn dozing=$dozing shade=$shadeShowing " +
            "bouncer=$bouncerShowing hub=$hubShowing state=$statusBarState"
}
