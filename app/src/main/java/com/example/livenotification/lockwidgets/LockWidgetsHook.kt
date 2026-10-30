package com.example.livenotification.lockwidgets

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.lang.ref.WeakReference
import com.example.livenotification.HookIds

/**
 * Hook ID：`LW.INFRA.APP_CTX`、`LW.INFRA.VIEW_ATTACH`、`LW.HOST.SHADE_FALLBACK`、
 * `LW.STATE.HUB_GATE`、`LW.STATE.BAR_STATE`、`LW.STATE.KEYGUARD_STATE`
 * — 落点表见 `tools/HOOK_MAP.md` §5
 *
 * 锁屏小组件的 SystemUI 注入。
 *
 * 与锁屏岛（[com.example.livenotification.island.hook.SystemUiHook]）完全独立：
 * 自己的 hook 回调、自己的日志文件、自己的视图，互不依赖。
 * 唯一共享的东西是「同一个 APK / 同一个 SystemUI 进程」。
 *
 * ============ 注入路径（按可靠性排序）============
 *  1. 全局 `android.view.View.onAttachedToWindow` + `id == keyguard_root_view`
 *     —— 不依赖 SystemUI 任何类的继承结构（hookAllMethods 不遍历父类，这条最稳）；
 *  2. 兜底：`NotificationShadeWindowView.onAttachedToWindow` 后 post + 多次重试，
 *     在消息队列里按 id 找 keyguard_root_view（attach 时子 View 还没 inflate）。
 */
class LockWidgetsHook(
    private val classLoader: ClassLoader,
    private val processName: String?
) {

    companion object {
        /** @id/keyguard_root_view，来自 SystemUI 的 public.xml（0x7f0a0460） */
        private const val KEYGUARD_ROOT_VIEW_ID = 0x7f0a0460
        private const val SYSTEMUI = "com.android.systemui"
    }

    private val gate = WidgetGate()

    @Volatile
    private var context: Context? = null

    @Volatile
    private var host: WidgetHostView? = null

    private var pendingRoot: WeakReference<View>? = null
    private var pendingSource: String = ""
    private var rerouteGuarded = false
    private var viewHookProven = false

    private val isMainProcess: Boolean
        get() = processName == null || processName == SYSTEMUI

    // ------------------------------------------------------------------ 安装

    fun install() {
        WidgetLog.mark(
            "${HookIds.tag(HookIds.LW_INFRA_VIEW_ATTACH)} 开始安装锁屏小组件 hook" +
                "（sdk=${android.os.Build.VERSION.SDK_INT} 进程=${processName ?: "?"}）"
        )
        val ctxOk = hookApplicationCreate()
        val viewOk = hookViewAttach()
        val shadeOk = hookShadeWindowFallback()
        val hubOk = hookOverlayState()
        val stateOk = hookStatusBarState()
        val keyguardOk = hookKeyguardState()

        WidgetLog.mark(
            "hook 汇总：context=$ctxOk viewAttach=$viewOk shadeFallback=$shadeOk " +
                "overlayState=$hubOk statusBar=$stateOk keyguard=$keyguardOk"
        )
    }

    // ------------------------------------------------------------------ Context

    private fun hookApplicationCreate(): Boolean = runCatching {
        val appClass = XposedHelpers.findClass("android.app.Application", classLoader)
        XposedBridge.hookAllMethods(
            appClass,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    // 这是 SystemUI 的启动路径：任何异常都不允许从这里抛出去
                    runCatching {
                        val app = param.thisObject as? Context ?: return@runCatching
                        onContextReady(app)
                    }.onFailure { WidgetLog.e("Application.onCreate 回调异常", it) }
                }
            }
        )
        WidgetLog.i("已挂 Application.onCreate（等待 Context）")
        true
    }.getOrElse {
        WidgetLog.e("挂 Application.onCreate 失败", it)
        false
    }

    private fun onContextReady(ctx: Context) {
        if (context != null) return
        if (!isMainProcess) {
            WidgetLog.mark("非 SystemUI 主进程（$processName），小组件不注入")
            return
        }
        context = ctx
        WidgetLog.init(File(ctx.filesDir, "lockwidgets"))
        WidgetLog.mark("Context 就绪，日志：${WidgetLog.logFilePath()}")
        gate.screenOn = readInteractive(ctx)
        gate.onChange = { host?.evaluateVisibility() }
        drainPending()
    }

    private fun readInteractive(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true
    }.getOrDefault(true)

    // ------------------------------------------------------------------ 注入点

    /**
     * 全局 View attach 判定。
     *
     * 每个 View attach 都会进一次回调，所以判定顺序刻意做成
     * 「先比 id（一次 int 比较）」，绝大多数 View 在这一步就被排除，
     * 且失败路径不打任何日志（否则真机上每秒上千行会淹没诊断信息）。
     */
    private fun hookViewAttach(): Boolean = runCatching {
        val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
        XposedBridge.hookAllMethods(
            viewClass,
            "onAttachedToWindow",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!viewHookProven) {
                            viewHookProven = true
                            WidgetLog.mark("全局 View hook 首次触发（证明 hook 已生效）")
                        }
                        val view = param.thisObject as? View ?: return@runCatching
                        if (view.id != KEYGUARD_ROOT_VIEW_ID) return@runCatching
                        attach(view, "View.onAttachedToWindow")
                    }.onFailure { WidgetLog.e("View attach 判定异常", it) }
                }
            }
        )
        WidgetLog.i("已挂 android.view.View.onAttachedToWindow（主注入路径）")
        true
    }.getOrElse {
        WidgetLog.e("挂 View.onAttachedToWindow 失败", it)
        false
    }

    /**
     * 兜底：从 NotificationShadeWindowView 里按 id 找。
     * onAttachedToWindow 触发时子 View 还没 inflate，必须延后并多次重试。
     */
    private fun hookShadeWindowFallback(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.shade.NotificationShadeWindowView", classLoader
        )
        val attempt = object : Runnable {
            override fun run() {
                runCatching {
                    val self = shadeRef?.get() ?: return@runCatching
                    if (host?.parent === self) return@runCatching
                    val kg = self.findViewById<View>(KEYGUARD_ROOT_VIEW_ID) ?: return@runCatching
                    WidgetLog.i("兜底路径命中：legacy_window_root -> keyguard_root_view")
                    attach(kg, "shade-fallback")
                }.onFailure { WidgetLog.e("兜底重试异常", it) }
            }
        }
        XposedBridge.hookAllMethods(
            clazz,
            "onAttachedToWindow",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val self = param.thisObject as? ViewGroup ?: return
                    shadeRef = WeakReference(self)
                    if (host?.parent === self) return
                    self.post(attempt)
                    for (delay in longArrayOf(300L, 900L, 2000L, 4000L)) {
                        self.postDelayed(attempt, delay)
                    }
                }
            }
        )
        WidgetLog.i("已挂 NotificationShadeWindowView.onAttachedToWindow（兜底路径）")
        true
    }.getOrElse {
        WidgetLog.e("兜底路径挂载失败", it)
        false
    }

    private var shadeRef: WeakReference<ViewGroup>? = null

    /**
     * 覆盖层门禁：微件界面 / 下拉通知栏 / PIN 键盘出现时，小组件必须让路。
     *
     * GlanceableHubContainerController 的三个字段是 public，
     * 直接缓存 Field 读，比每次反射查表便宜得多。
     */
    private fun hookOverlayState(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.shade.GlanceableHubContainerController", classLoader
        )
        val fHub = runCatching { clazz.getField("hubShowing") }.getOrNull()
        val fShade = runCatching { clazz.getField("shadeShowing") }.getOrNull()
        val fBouncer = runCatching { clazz.getField("anyBouncerShowing") }.getOrNull()

        gate.overlayProbe = probe@{
            val inst = hubInstance ?: return@probe
            runCatching {
                gate.hubShowing = fHub?.getBoolean(inst) ?: false
                gate.shadeShowing = fShade?.getBoolean(inst) ?: false
                gate.bouncerShowing = fBouncer?.getBoolean(inst) ?: false
            }
        }

        XposedBridge.hookAllConstructors(
            clazz,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    hubInstance = param.thisObject
                    WidgetLog.mark("已捕获 GlanceableHubContainerController（覆盖层门禁就绪）")
                }
            }
        )
        WidgetLog.i("已挂 GlanceableHubContainerController 构造（字段：${listOfNotNull(fHub, fShade, fBouncer).size}/3）")
        true
    }.getOrElse {
        WidgetLog.w("覆盖层门禁不可用（${it.message}）—— 通知栏/密码界面可能盖不住小组件")
        false
    }

    @Volatile
    private var hubInstance: Any? = null

    /** StatusBarStateControllerImpl：doze 渐变 + 状态机 */
    private fun hookStatusBarState(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.StatusBarStateControllerImpl", classLoader
        )

        hookInHierarchy(clazz, "setState", 2) { param ->
            val state = param.args.getOrNull(0) as? Int ?: return@hookInHierarchy
            gate.statusBarState = state
            gate.notifyChanged()
        }

        hookInHierarchy(clazz, "setDozeAmountInternal", 1) { param ->
            val amount = param.args.getOrNull(0) as? Float ?: return@hookInHierarchy
            // doze 渐变值是「跟随屏幕亮度」的真实信号：0=亮屏、1=完全进入 AOD。
            // 比按时间猜可靠得多（锁屏岛那边为此踩过 300ms/600ms 都对不齐的坑）。
            val dozing = amount > 0.5f ||
                runCatching { XposedHelpers.getBooleanField(param.thisObject, "mIsDozing") }.getOrDefault(false)
            gate.dozing = dozing
            gate.notifyChanged()
        }

        hookInHierarchy(clazz, "updateUpcomingState", -1) { param ->
            gate.dozing = runCatching {
                XposedHelpers.getBooleanField(param.thisObject, "mIsDozing")
            }.getOrDefault(gate.dozing)
            gate.notifyChanged()
        }

        WidgetLog.i("已挂 StatusBarStateControllerImpl（setState / doze）")
        true
    }.getOrElse {
        WidgetLog.e("挂 StatusBarStateControllerImpl 失败", it)
        false
    }

    /** KeyguardStateControllerImpl：锁屏是否显示、是否被遮挡、屏幕是否点亮 */
    private fun hookKeyguardState(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl", classLoader
        )

        for (name in listOf("notifyKeyguardState", "notifyKeyguardGoingAway")) {
            hookInHierarchy(clazz, name, -1) { param -> readKeyguardFields(param.thisObject, name) }
        }

        // 注意：不要用 update(Z) 的参数当 screenOn。
        // 反编译显示它被 KeyguardUpdateMonitorCallback 的多个回调复用，
        // 参数语义随调用点变化（真机上一直读到 false，把门禁卡死了）。
        // 亮灭屏改由宿主轮询 PowerManager.isInteractive()，见 WidgetHostView。
        hookInHierarchy(clazz, "update", 1, selfOnly = true) { param ->
            readKeyguardFields(param.thisObject, "update")
        }

        WidgetLog.i("已挂 KeyguardStateControllerImpl")
        true
    }.getOrElse {
        WidgetLog.e("挂 KeyguardStateControllerImpl 失败", it)
        false
    }

    private fun readKeyguardFields(obj: Any?, source: String) {
        runCatching {
            gate.keyguardShowing = XposedHelpers.getBooleanField(obj, "mShowing")
            gate.keyguardOccluded = runCatching {
                XposedHelpers.getBooleanField(obj, "mOccluded")
            }.getOrDefault(false)
            gate.notifyChanged()
            WidgetLog.i("$source: keyguard=${gate.keyguardShowing} occluded=${gate.keyguardOccluded} screenOn=${gate.screenOn}")
        }.onFailure { WidgetLog.i("读取 keyguard 字段失败($source)：${it.message}") }
    }

    // ------------------------------------------------------------------ 挂载

    private fun attach(root: View, source: String) {
        if (root.id != KEYGUARD_ROOT_VIEW_ID) return

        val ctx = context
        if (ctx == null) {
            // 时序竞态：锁屏根布局可能在 Application.onCreate 之前就挂载。
            // View 只 attach 一次，丢弃就永久失去机会，所以先暂存。
            pendingRoot = WeakReference(root)
            pendingSource = source
            WidgetLog.w("$source 命中锁屏根布局，但 Context 未就绪 —— 已暂存")
            return
        }
        if (!isMainProcess) return

        if (Looper.myLooper() != Looper.getMainLooper()) {
            if (rerouteGuarded) {
                WidgetLog.w("attach 非主线程重入，丢弃本次（避免自激）")
                return
            }
            rerouteGuarded = true
            root.post {
                rerouteGuarded = false
                attach(root, "$source/post")
            }
            return
        }
        rerouteGuarded = false

        val container = findShadeWindow(root)
        if (container == null) {
            WidgetLog.w("找不到 NotificationShadeWindowView（祖先=${describeAncestors(root)}）")
            return
        }

        val existing = host
        if (existing != null && existing.parent === container) {
            existing.evaluateVisibility()
            return
        }
        existing?.let {
            runCatching { it.stop(); container.removeView(it) }
            host = null
        }

        val view = WidgetHostView(ctx, root, gate)
        val index = runCatching {
            val kg = container.findViewById<View>(KEYGUARD_ROOT_VIEW_ID)
            if (kg != null) container.indexOfChild(kg) + 1 else container.childCount
        }.getOrDefault(container.childCount).coerceIn(0, container.childCount)

        val ok = runCatching {
            container.addView(
                view,
                index,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            view.start()
            true
        }.getOrElse {
            WidgetLog.e("addView 失败", it)
            false
        }

        if (ok) {
            host = view
            WidgetLog.mark(
                "小组件已注入（$source）容器=${container.javaClass.simpleName} " +
                    "index=$index/${container.childCount}"
            )
        }
    }

    private fun drainPending() {
        val ref = pendingRoot ?: return
        val view = ref.get()
        pendingRoot = null
        if (view == null) {
            WidgetLog.i("暂存的锁屏根布局已被回收，等待下一次 attach")
            return
        }
        WidgetLog.mark("补挂暂存的锁屏根布局（来源=$pendingSource）")
        attach(view, "pending:$pendingSource")
    }

    private fun findShadeWindow(root: View): ViewGroup? {
        var parent = root.parent
        while (parent != null) {
            if (parent is ViewGroup &&
                parent.javaClass.simpleName.contains("NotificationShadeWindowView")
            ) {
                return parent
            }
            parent = (parent as? View)?.parent
        }
        return root.parent as? ViewGroup
    }

    private fun describeAncestors(view: View): String {
        val names = ArrayList<String>()
        var p: android.view.ViewParent? = view.parent
        var guard = 0
        while (p != null && guard++ < 8) {
            names.add(p.javaClass.simpleName)
            p = (p as? View)?.parent
        }
        return names.joinToString(" < ")
    }

    // ------------------------------------------------------------------ 工具

    /** 在继承链上找到真正声明了该方法的类再挂（hookAllMethods 不遍历父类） */
    private fun hookInHierarchy(
        start: Class<*>,
        name: String,
        arity: Int,
        selfOnly: Boolean = false,
        callback: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        val selfDeclares = runCatching {
            start.declaredMethods.any { it.name == name && (arity < 0 || it.parameterCount == arity) }
        }.getOrDefault(false)
        if (selfOnly && !selfDeclares) {
            WidgetLog.i("$name：${start.simpleName} 未重写，跳过（避免误挂父类实现）")
            return false
        }

        var clazz: Class<*>? = start
        while (clazz != null && clazz != Any::class.java) {
            val declares = runCatching {
                clazz!!.declaredMethods.any { it.name == name && (arity < 0 || it.parameterCount == arity) }
            }.getOrDefault(false)
            if (declares) {
                return runCatching {
                    XposedBridge.hookAllMethods(
                        clazz,
                        name,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching { callback(param) }
                                    .onFailure { WidgetLog.e("$name 回调异常", it) }
                            }
                        }
                    )
                    WidgetLog.i("已挂 $name（声明类=${clazz.name}）")
                    true
                }.getOrElse {
                    WidgetLog.e("挂 $name 失败", it)
                    false
                }
            }
            clazz = clazz.superclass
        }
        WidgetLog.w("$name：继承链上没有声明（arity=$arity）")
        return false
    }
}
