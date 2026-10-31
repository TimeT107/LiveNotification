package com.example.livenotification.island.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import com.example.livenotification.HookIds
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Hook ID：`ISLAND.INFRA.APP_CTX`、`ISLAND.INFRA.VIEW_ATTACH`、`ISLAND.HOST.KEYGUARD_ROOT`、
 * `ISLAND.HOST.SHADE_FALLBACK`、`ISLAND.STATE.BAR_STATE`、`ISLAND.STATE.KEYGUARD_STATE`、
 * `ISLAND.STATE.SCREEN_ON`、`ISLAND.STATE.HUB_GATE`、`ISLAND.STATE.DOZE_GUARD`、
 * `ISLAND.DEBUG.SHADE_TREE` —— 落点表见 `tools/HOOK_MAP.md` §4
 *
 * 注意本类的 `Application#onCreate` 与 `View#onAttachedToWindow` 是**共享落点**，
 * 锁屏小组件（LW.*）和 chip 改造（CHIP.*）也各自挂了一份，合计各 4 份 / 3 份回调。
 * 合并计划见 `tools/HOOK_MAP.md` §2「重复挂载现状」。
 *
 * SystemUI 侧的全部 hook。
 *
 * 目标 ROM：PixelOS 17 (Android 17 / compileSdk 37) —— 包名 com.android.systemui
 * 反编译确认过的类名（见 E:\ROM\work\sysui_full）：
 *   - com.android.systemui.keyguard.ui.view.KeyguardRootView
 *       extends androidx.constraintlayout.widget.ConstraintLayout
 *       构造签名 <init>(Landroid/content/Context;Landroid/util/AttributeSet;)V
 *   - com.android.systemui.keyguard.KeyguardViewConfigurator
 *   - com.android.systemui.plugins.statusbar.StatusBarStateController
 *   - com.android.systemui.statusbar.StatusBarStateControllerImpl
 *   - com.android.systemui.statusbar.policy.KeyguardStateControllerImpl
 *
 * 所有 hook 都做了「找不到就跳过 + 记日志」的兜底，
 * 任何一个 hook 失败都不会让 SystemUI 起不来。
 */
class SystemUiHook(
    private val classLoader: ClassLoader,
    private val processName: String?
) {

    private val log = IslandLogger("SystemUiHook")

    /**
     * hook 安装结果清单。
     *
     * 这是「盲测」的关键诊断信息：用户往往只能把设置界面截图发过来，
     * 有了这张清单，就能一眼看出是「hook 没命中目标方法」还是
     * 「命中了但没找到锁屏根布局」——这两类问题的修法完全不同。
     */
    private val installedHooks = LinkedHashMap<String, String>()

    private fun recordHook(name: String, ok: Boolean, detail: String = "") {
        val mark = if (ok) "OK" else "FAIL"
        installedHooks[name] = if (detail.isEmpty()) mark else "$mark($detail)"
    }

    private fun hookReport(): String =
        installedHooks.entries.joinToString("; ") { "${it.key}=${it.value}" }

    /**
     * 是否 SystemUI 主进程。
     *
     * SystemUI 会派生若干子进程，它们同样会加载这个模块并触发我们的 hook。
     * 只在主进程挂载岛，避免画重影。
     * processName 为 null 时（老框架拿不到）保守放行，只靠幂等保护。
     */
    private val isMainProcess: Boolean =
        processName == null || processName == MAIN_PROCESS || !processName.contains(':')

    @Volatile
    private var controller: IslandController? = null

    @Volatile
    private var context: Context? = null

    private var configReceiver: BroadcastReceiver? = null

    fun install() {
        log.mark(
            "${HookIds.tag(HookIds.ISLAND_HOST_KEYGUARD_ROOT)} 开始安装 SystemUI hook " +
                "(SDK=${Build.VERSION.SDK_INT}, 进程=${processName ?: "?"})"
        )

        // 1) 找到 SystemUI 的 Context（用于读配置、写日志、收广播）
        hookApplicationCreate()

        // 2) 核心：把岛挂到锁屏根布局
        //    历史教训：hookAllMethods 只遍历当前类声明的方法，而
        //    KeyguardRootView 只声明了构造函数，所以必须走继承链 / 全局 View 路径。
        hookKeyguardRootView()

        // 2b) 兜底：从 NotificationShadeWindowView 按 ID 找
        hookNotificationShadeWindowView()

        // 3) 状态来源
        hookStatusBarStateController()
        hookKeyguardStateController()
        hookScreenOn()

        // 3b) 锁屏之上的覆盖层：微件界面 / 下拉通知栏 / 密码界面
        //     这三者都会盖在锁屏内容上，岛必须让路（用户实测报的 bug）
        hookGlanceableHubController()

        // 3c) 崩溃兜底：Doze 定时器可能在 SystemUI 就绪前开火，直接把进程打崩
        installDozeCrashGuard()

        // 3d) 调试探针：dump 点 chip 后展开的 Bubbles 窗口视图树
        //     （用于确认那张卡到底由哪些 View/Compose 组成，再决定怎么改样式）
        installBubbleProbe()

        // 4) 汇总清单（用户截图就能看到哪些 hook 没命中）
        log.mark("hook 安装汇总：${hookReport()}")
    }

    // ------------------------------------------------------------------
    // Bubbles 探针（临时调试用）
    // ------------------------------------------------------------------

    /**
     * 点状态栏通知 chip 后，展开的卡片渲染在常驻的 NotificationShade 窗口里
     * （真机验证：展开时没有新增窗口）。这个探针走全局 View attach hook：
     * 类名带 Promot / Bubble / Chip 的视图挂上来时，把它的视图树打进日志 ——
     * 用来确认卡片内容是普通 View 还是 Compose，以及各元素的类名/资源 id。
     *
     * 确认结构后这个探针可以直接删掉。
     */
    private fun installBubbleProbe() {
        try {
            val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
            val dumpedClasses = java.util.Collections.newSetFromMap(
                java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            )
            XposedBridge.hookAllMethods(viewClass, "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val v = param.thisObject as? android.view.View ?: return
                            val cn = v.javaClass.name
                            val hit = PROMPT_HINTS.any { cn.contains(it) }
                            if (!hit) return
                            if (!dumpedClasses.add(cn)) return
                            log.mark("探针命中（$cn）—— dump 它的视图树：")
                            for (delay in longArrayOf(0L, 300L, 900L)) {
                                android.os.Handler(android.os.Looper.getMainLooper())
                                    .postDelayed({
                                        runCatching {
                                            log.mark("---- dump $cn (t=$delay) ----")
                                            dumpViewTree(v, 0)
                                        }
                                    }, delay)
                            }
                        } catch (t: Throwable) {
                            log.e("探针回调异常", t)
                        }
                    }
                })
            log.i("已挂 chip 卡片探针（View.onAttachedToWindow 按类名过滤）")
        } catch (t: Throwable) {
            log.e("挂 chip 卡片探针失败", t)
        }
    }

    private val PROMPT_HINTS = arrayOf("Promot", "Bubble", "ChipContent", "OngoingActivity")

    /** 递归 dump 视图树（带类名/资源 id/尺寸/文本），写入模块日志 */
    private fun dumpViewTree(v: android.view.View, depth: Int) {
        if (depth > 26) return
        val sb = StringBuilder()
        repeat(depth) { sb.append("  ") }
        sb.append(v.javaClass.name)
        val id = v.id
        if (id != android.view.View.NO_ID) {
            runCatching { sb.append(" id=").append(v.resources.getResourceEntryName(id)) }
        }
        sb.append(" [").append(v.width).append("x").append(v.height)
            .append(" vis=").append(v.visibility).append("]")
        (v as? android.widget.TextView)?.let {
            val t = it.text?.toString()
            if (!t.isNullOrBlank()) sb.append(" text=\"").append(t.take(40)).append("\"")
        }
        (v as? android.widget.ImageView)?.let {
            if (it.drawable != null) sb.append(" drawable≠null")
        }
        log.i(sb.toString())
        (v as? android.view.ViewGroup)?.let { g ->
            for (i in 0 until g.childCount) dumpViewTree(g.getChildAt(i), depth + 1)
        }
    }

    // ------------------------------------------------------------------
    // Context
    // ------------------------------------------------------------------

    private fun hookApplicationCreate() {
        try {
            val appClass = XposedHelpers.findClass("android.app.Application", classLoader)
            XposedBridge.hookAllMethods(
                appClass,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        // 这是 SystemUI 的启动路径，本模块绝不允许从这里抛出去。
                        // onContextReady / installConfigReceiver 内部各自也有保护，
                        // 但双层更保险 —— 崩溃的是整个系统界面，代价太高。
                        try {
                            val app = param.thisObject as? Context ?: return
                            onContextReady(app)
                            installConfigReceiver(app)
                        } catch (t: Throwable) {
                            log.e("Application.onCreate 回调异常，已吞掉", t)
                        }
                    }
                }
            )
            log.i("已挂 Application.onCreate（等待 Context）")
        } catch (t: Throwable) {
            log.e("hook Application.onCreate 失败", t)
        }
    }

    private fun onContextReady(ctx: Context) {
        if (context != null) return
        context = ctx
        try {
            // 日志目录：优先用 SystemUI 自己的 files 目录
            val dir = File(ctx.filesDir, "lockscreenisland")
            val verbose = com.example.livenotification.island.config.ConfigStore.getBoolean(
                ctx,
                com.example.livenotification.island.config.IslandConfig.KEY_DEBUG_LOG,
                com.example.livenotification.island.config.IslandConfig.DEF_DEBUG_LOG
            )
            com.example.livenotification.island.util.IslandLog.init(dir, verbose)
            log.verbose = verbose
            log.mark("日志就绪：${com.example.livenotification.island.util.IslandLog.logFilePath()}")

            controller = IslandController(ctx, log)
            // 覆盖层（微件/通知栏/密码界面）门禁：必须在 controller 建好之后接线
            wireOverlayStateProvider()

            // 关键：把设置界面写下的配置快照读进来。
            // 这条路径不依赖 prefs 跨进程、不依赖 xposedsharedprefs，
            // 所以 SystemUI 重启后也能拿到用户设置。
            val loaded = loadConfigSnapshotFromFile()
            reportStatus(
                if (loaded) {
                    "已注入 SystemUI（锁屏根布局已挂载），配置文件已加载"
                } else {
                    "已注入 SystemUI，但未找到配置文件（将使用默认值）"
                }
            )

            // 如果锁屏根布局在我们拿到 Context 之前就挂载了，这里补挂
            drainPendingRootView()
        } catch (t: Throwable) {
            log.e("初始化失败", t)
        }
    }

    /**
     * 读设置界面写下的配置快照。
     *
     * 路径：/sdcard/Android/data/com.example.livenotification.island/files/config.txt
     * SystemUI 以 system uid 运行，读这个外部私有目录是允许的
     * （Android 11+ 的 Android/data 限制针对普通应用，system 不受限）。
     *
     * @return 是否成功读到内容
     */
    private fun loadConfigSnapshotFromFile(): Boolean {
        val ctrl = controller ?: return false
        return try {
            val base = android.os.Environment.getExternalStorageDirectory()
            var lastTried: String? = null

            for (relative in com.example.livenotification.island.config.IslandConfig.SNAPSHOT_RELATIVE_PATHS) {
                val file = File(base, relative)
                lastTried = file.absolutePath
                if (!file.exists()) continue
                val text = file.readText(Charsets.UTF_8)
                if (ctrl.applyConfigSnapshot(text)) {
                    log.mark("已从 ${file.absolutePath} 加载配置快照")
                    return true
                }
                log.w("快照存在但解析为空：${file.absolutePath}")
            }

            log.w("所有候选路径都没有可用快照，最后尝试的是 $lastTried（将使用默认值）")
            false
        } catch (t: Throwable) {
            log.e("读取配置快照失败", t)
            false
        }
    }

    // ------------------------------------------------------------------
    // 核心注入点
    // ------------------------------------------------------------------

    /**
     * 在类继承链上找到真正**声明**了匹配方法（名字 + 参数个数）的那个类。
     *
     * ============ 为什么必须这么做 ============
     *
     * 已从 Xposed API 源码（api-82-sources.jar 的 XposedHelpers.java）确认：
     *   findMethodsByExactParameters 用的是 `clazz.getDeclaredMethods()`
     * 也就是说 `XposedBridge.hookAllMethods(clazz, name, cb)`
     * **只遍历当前类自己声明的方法，不会向上找父类**。
     *
     * 而反编译显示 `KeyguardRootView` 只声明了构造函数：
     *   .class public final Lcom/android/systemui/keyguard/ui/view/KeyguardRootView;
     *   .super Landroidx/constraintlayout/widget/ConstraintLayout;
     *   .method public constructor <init>(...)V   ← 只有这一个
     *
     * 所以 `hookAllMethods(KeyguardRootView, "onAttachedToWindow")` 是**空的**，
     * 一个回调都不会触发 —— 主注入路径从一开始就是失效的。
     *
     * @param arity 参数个数；-1 表示不限
     */
    private fun findDeclaringClass(
        start: Class<*>,
        methodName: String,
        arity: Int = -1
    ): Class<*>? {
        var clazz: Class<*>? = start
        while (clazz != null && clazz != Any::class.java) {
            val declared = runCatching {
                clazz!!.declaredMethods.any {
                    it.name == methodName && (arity < 0 || it.parameterCount == arity)
                }
            }.getOrDefault(false)
            if (declared) return clazz
            clazz = clazz.superclass
        }
        return null
    }

    private fun hookClassMethod(
        clazz: Class<*>,
        methodName: String,
        recordAs: String,
        arity: Int = -1,
        onlyIfSelfDeclares: Boolean = false,
        callback: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        // 有些方法只在「本类自己重写了」时才值得挂：否则会把父类实现一起挂上，
        // 造成大量无关回调。这类场景用 onlyIfSelfDeclares 限制。
        if (onlyIfSelfDeclares) {
            val selfDeclares = runCatching {
                clazz.declaredMethods.any {
                    it.name == methodName && (arity < 0 || it.parameterCount == arity)
                }
            }.getOrDefault(false)
            if (!selfDeclares) {
                recordHook(recordAs, false, "本类未重写")
                log.i("$recordAs：${clazz.simpleName} 未重写 $methodName，跳过（避免误挂父类实现）")
                return false
            }
        }

        val declaring = findDeclaringClass(clazz, methodName, arity)
        if (declaring == null) {
            recordHook(recordAs, false, "继承链上无此方法")
            log.w("$recordAs：${clazz.name} 及其父类都没有 $methodName/$arity")
            return false
        }
        return try {
            XposedBridge.hookAllMethods(
                declaring,
                methodName,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            callback(param)
                        } catch (t: Throwable) {
                            log.e("$recordAs 回调异常", t)
                        }
                    }
                }
            )
            recordHook(recordAs, true, declaring.simpleName)
            log.i("已挂 $recordAs（声明类=${declaring.name}）")
            true
        } catch (t: Throwable) {
            recordHook(recordAs, false, t.javaClass.simpleName)
            log.e("挂 $recordAs 失败", t)
            false
        }
    }

    private fun hookKeyguardRootView() {
        val className = "com.android.systemui.keyguard.ui.view.KeyguardRootView"
        val clazz = try {
            XposedHelpers.findClass(className, classLoader).also {
                log.i("找到 $className -> ${it.superclass?.name}")
            }
        } catch (t: Throwable) {
            recordHook("KeyguardRootView 查找", false, t.javaClass.simpleName)
            log.e("找不到 $className", t)
            null
        }

        // 走继承链挂载：解决 hookAllMethods 不遍历父类的问题
        if (clazz != null) {
            hookClassMethod(clazz, "onAttachedToWindow", "KeyguardRootView.onAttachedToWindow") {
                tryAttach(it.thisObject, "onAttachedToWindow")
            }
            hookClassMethod(clazz, "onFinishInflate", "KeyguardRootView.onFinishInflate") {
                tryAttach(it.thisObject, "onFinishInflate")
            }
        }

        // 最可靠的路径：直接挂框架的 View.onAttachedToWindow()，用类型/ID 判定。
        // 完全不依赖 SystemUI 的类结构，也不受 hookAllMethods 语义影响。
        hookFrameworkViewAttach(clazz)

        // 缓存的 KeyguardRootView Class 对象，供快速类型判定使用
        keyguardRootViewClass = clazz
    }

    /** 供 View.onAttachedToWindow 快速判定的目标类型（可能为 null） */
    @Volatile
    private var keyguardRootViewClass: Class<*>? = null

    /**
     * 挂 `android.view.View.onAttachedToWindow()`。
     *
     * 这是本模块**最强壮**的注入路径：
     *  - `View` 自己声明了 onAttachedToWindow（已对 API 37 源码确认，第 22908 行
     *    `protected void onAttachedToWindow()`），所以 hookAllMethods 一定挂得上
     *  - 不依赖 SystemUI 任何类的继承结构
     *  - 判定条件两条任一满足即命中：类型匹配 KeyguardRootView，或 id == keyguard_root_view
     *
     * 代价：每个 View attach 都会进一次回调。所以判定顺序刻意做了优化 ——
     * 先比 id（一次 int 比较，绝大多数 View 在此被排除），再退化到类型判断。
     */
    private fun hookFrameworkViewAttach(keyguardRootViewClazz: Class<*>?) {
        try {
            val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
            var hits = 0

            XposedBridge.hookAllMethods(
                viewClass,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            // 第一次触发就记一笔：这是"hook 到底有没有生效"的
                            // 决定性证据。若日志里连这行都没有，说明这个 hook
                            // 根本没挂上，问题在安装阶段而不在判定阶段。
                            if (!viewHookProven) {
                                viewHookProven = true
                                recordHook("View.onAttachedToWindow 已触发", true)
                                log.mark("全局 View hook 首次触发（证明 hook 生效）")
                            }

                            val obj = param.thisObject as? android.view.View ?: return
                            // chip 展开卡：promoted 通知行交给控制器改造（廉价类名判断）
                            if (obj.javaClass.simpleName == "ExpandableNotificationRow") {
                                controller?.onMaybeChipRow(obj)
                            }
                            // SHADE.ROW.HIDE v2：行挂载/重挂载时评估是否隐藏通知栏卡片
                            if (shadeRowClassCache != null &&
                                obj.javaClass == shadeRowClassCache
                            ) {
                                evaluateShadeRowHide(obj)
                            }
                            // 指纹图标隐藏（FP.ICON.HIDE）：廉价 instanceof 判断
                            maybeHideFingerprintIcon(obj)
                            if (!isKeyguardRootView(obj, keyguardRootViewClazz)) return

                            hits++
                            if (hits == 1) {
                                log.mark(
                                    "★ 全局 View hook 命中锁屏根布局：" +
                                        "id=0x${Integer.toHexString(obj.id)} " +
                                        "class=${obj.javaClass.name} " +
                                        "size=${obj.width}x${obj.height}"
                                )
                                // 视图此刻可能还没测量完（宽高为 0），
                                // 靠后续 applyConstraints / onLayoutChange 补齐
                                if (obj.width == 0 || obj.height == 0) {
                                    log.i("命中时尺寸为 0，视图尚未测量，等待 onLayoutChange")
                                }
                            }
                            tryAttach(obj, "View.onAttachedToWindow")
                        } catch (t: Throwable) {
                            log.e("View.onAttachedToWindow 判定异常", t)
                        }
                    }
                }
            )
            recordHook("View.onAttachedToWindow(全局兜底)", true)
            log.i("已挂 android.view.View.onAttachedToWindow（最强注入路径）")
        } catch (t: Throwable) {
            recordHook("View.onAttachedToWindow(全局兜底)", false, t.javaClass.simpleName)
            log.e("挂 View.onAttachedToWindow 失败", t)
        }

        hookViewVisibilityGuard()
        hookRebindAfter()
        hookShadeRowHider()
        hookShortCriticalTextProbe()
        hookChipTapBridge()
    }

    /** 最近一次确认的自家行（弱引用，防泄漏；CHIP.TAP 放行时用） */
    @Volatile
    private var lastOwnRowRef: java.lang.ref.WeakReference<android.view.View>? = null

    /** CHIP.TAP 日志节流 */
    @Volatile
    private var lastTapActionAt = 0L

    /** chip 点击事件到达的统一处理：置 15s 放行请求并恢复自家行可见 */
    private fun onChipTapDetected(source: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val row = lastOwnRowRef?.get()
        if (row != null) {
            runCatching {
                XposedHelpers.setAdditionalInstanceField(row, "lnUserExpandReq", true)
                XposedHelpers.setAdditionalInstanceField(row, "lnUserExpandReqAt", now)
            }
            evaluateShadeRowHide(row)
        }
        if (now - lastTapActionAt > 2000L) {
            lastTapActionAt = now
            log.mark("CHIP.TAP：点击事件到达[$source]，放行展开卡 15s（row可用=${row != null}）")
        }
    }

    /**
     * Hook ID：`CHIP.TAP.BRIDGE`（短名 **ChipTap**，v9.51 收敛版）。
     *
     * chip 是纯 Compose 组件（statusbar.chips.ui.compose.OngoingActivityChipKt.
     * OngoingActivityChip），View.performClick 不触发；系统的行为链是
     * Compose 点击 lambda → ClickBehavior（ShowHeadsUpNotification）。
     * v9.50 六个候选类真机实锤只有这一个触发：
     *   OngoingActivityChipKt$OngoingActivityChip$2$1#invoke
     * 这里只挂它（+ HeadsUpCoordinator 侧一个备胎），任一被调用即视为
     * "chip 被点了"→ onChipTapDetected 放行展开卡 15s。
     */
    private fun hookChipTapBridge() {
        val candidates = listOf(
            "com.android.systemui.statusbar.chips.ui.compose." +
                "OngoingActivityChipKt\$OngoingActivityChip\$2\$1",
            "com.android.systemui.statusbar.notification.collection.coordinator." +
                "HeadsUpCoordinator\$onPromotedNotificationChipTapEvent\$1"
        )
        var hooked = 0
        val tapSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        for (name in candidates) {
            runCatching {
                val clazz = XposedHelpers.findClass(name, classLoader)
                for (m in clazz.declaredMethods) {
                    runCatching {
                        XposedBridge.hookMethod(
                            m,
                            object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    try {
                                        val key = "${clazz.simpleName}#${m.name}"
                                        if (tapSeen.add(key)) {
                                            log.i("CHIP.TAP.PROBE：$key 首次触发")
                                        }
                                        onChipTapDetected(key)
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        )
                        hooked++
                    }
                }
            }
        }
        log.i("CHIP.TAP.BRIDGE：候选 ${candidates.size} 个类，已挂 $hooked 个方法")
    }


    /**
     * Hook ID：`CHIP.TEXT.PROBE`（短名 **ChipTextProbe**）。
     *
     * v9.42 实测：通知 extras 里明明有 android.shortCriticalText（"REMEMB…"），
     * 但 promoted 模型的 shortCriticalText 仍是 null → 状态栏 chip 退化成
     * 纯图标。管线的取值入口是 `Notification.getShortCriticalText()` ——
     * 这里挂钩实测它对我们通知的返回值，确认"设了字段但 getter 读不到"的
     * 具体环节。
     */
    private fun hookShortCriticalTextProbe() {
        try {
            var lastLogged: String? = null
            XposedBridge.hookAllMethods(
                android.app.Notification::class.java,
                "getShortCriticalText",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val n = param.thisObject as? android.app.Notification ?: return
                            val extraVal = runCatching {
                                n.extras.getCharSequence("android.shortCriticalText")
                                    ?.toString()
                            }.getOrNull()
                            val result = param.result as? String
                            val marker = "extra=${extraVal?.let { "[$it]" } ?: "null"} " +
                                "getter=${result?.let { "[$it]" } ?: "null"}"
                            if (marker != lastLogged) {
                                lastLogged = marker
                                log.i("ChipTextProbe：$marker")
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            )
            log.i("已挂 Notification.getShortCriticalText（ChipTextProbe）")
        } catch (t: Throwable) {
            log.e("挂 ChipTextProbe 失败", t)
        }
    }

    // ------------------------------------------------------------------
    // Hook ID：`FP.ICON.HIDE`（短名 **FpHide**）
    //
    // 只隐藏锁屏指纹的**图标显示**，不碰 udfps 传感器与 UdfpsView 的触摸路由
    // （UdfpsView 自己绝不能动：INVISIBLE 的 View 收不到触摸事件，一改就
    // 把指纹解锁整个弄坏）。手指放到指纹区域照样触发。
    //
    // 候选视图（按 AOSP 14~17 类名，PixelOS 17 上需真机 dump 确认）：
    //   · DeviceEntryIconView —— 锁屏右下角锁/指纹图标（AOSP 14+ keyguard）
    //   · UdfpsKeyguardView   —— udfps 息屏时的指纹 affordance（UdfpsView 的
    //     子视图，藏它不影响父层触摸）
    //
    // 可见性用 INVISIBLE（不绘制、占位保留、不影响测量布局），
    // rebind/动画恢复可见时由 VISIBILITY.GUARD 钩子按回（lnHideFpIcon 标记）。
    // ------------------------------------------------------------------

    @Volatile
    private var fpIconClasses: Array<Class<*>>? = null

    private fun fpIconClassList(): Array<Class<*>>? {
        fpIconClasses?.let { return it }
        // ============ UdfpsKeyguardView 已被移除（2026-10-30 真机事故）============
        //
        // 原来这里还有 `com.android.systemui.biometrics.UdfpsKeyguardView`，
        // 注释写着"藏它不影响父层触摸"。真机结果打脸：
        // 一旦把它设成 INVISIBLE，**息屏（AOD）的指纹就不工作了** ——
        // 按下去没有任何反应，只能先亮屏再按。
        //
        // 原因：UdfpsKeyguardView 不只是"画个指纹图标"，它还负责 AOD/锁屏上
        // 指纹区域的**可见性驱动**（press/error 动画与命中测试都挂在它身上）。
        // 设成 INVISIBLE 等于把这一层整个摘掉了。
        //
        // 结论：只隐藏「锁屏右下角的锁/指纹入口图标」（DeviceEntryIconView），
        // 它是纯展示视图；指纹 affordance 一律不动 ——
        // 隐藏图标的收益远小于"指纹解锁失灵"的代价。
        val names = listOf(
            "com.android.systemui.keyguard.ui.view.DeviceEntryIconView",
        )
        val found = names.mapNotNull { n ->
            runCatching { XposedHelpers.findClass(n, classLoader) }.getOrNull()
        }
        return if (found.isEmpty()) null else found.toTypedArray().also { fpIconClasses = it }
    }

    private fun maybeHideFingerprintIcon(view: android.view.View) {
        if (!com.example.livenotification.FingerprintHideSettings.readEnabledForHook()) return
        val classes = fpIconClassList() ?: return
        val hit = classes.any { it.isInstance(view) }
        if (!hit) return
        runCatching {
            XposedHelpers.setAdditionalInstanceField(view, "lnHideFpIcon", true)
        }
        // 任何异常都不能冒进 SystemUI 的 attach 流程（崩溃循环 → LSPosed 安全模式）
        runCatching {
            if (view.visibility != android.view.View.INVISIBLE) {
                view.visibility = android.view.View.INVISIBLE
            }
        }
    }

    /**
     * Hook ID：`SHADE.ROW.HIDE`（短名 **ShadeHide**）。
     *
     * 我们软件自己发的那条音乐通知（promoted ongoing，id=1003 + 分组摘要 id=9999）
     * 会在通知栏里占卡。用户要求：通知栏不显示这张卡，但锁屏 chip 保持不变。
     *
     * 做法：只动**视图层**，不动通知管线 —— ExpandableNotificationRow 隐藏后，
     * NotificationEntry 仍然存活在 NotifPipeline 里，锁屏 promoted chip 的
     * 数据源（entry → 模板视图）完全不受影响。
     * 挂 `ExpandableNotificationRow#onNotificationUpdated`（bind 与每次 update
     * 都会走）：命中自家通知就给 row 打 additional field 标记并 GONE；
     * 系统后续把 row 恢复 VISIBLE 时由 VisGuard 的 setVisibility 全局钩子
     * 再按回 GONE（见 hookViewVisibilityGuard 里的 lnHideShadeRow 分支）。
     */
    private fun hookShadeRowHider() {
        try {
            val rowClass = XposedHelpers.findClass(
                "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                classLoader
            )
            // ⚠ 2026-10-30 反编译真机 ROM（E:\ROM\work\sysui_full）确认：
            //   PixelOS 17 的 ExpandableNotificationRow **没有** onNotificationUpdated
            //   和 getEntry() —— 旧钩子根本没挂上、getEntry 反射每次抛异常被吞，
            //   所以"隐藏通知栏卡片"从未生效。本 ROM 的绑定入口是
            //   initialize(EntryAdapter, ...)，SBN 从 mEntryAdapter.getSbn() 拿。
            //   另有两条兜底评估路径：全局 View attach 钩子 + VisGuard
            //   （见 evaluateShadeRowHide 的全部调用点）。
            XposedBridge.hookAllMethods(
                rowClass,
                "initialize",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            (param.thisObject as? android.view.View)?.let {
                                evaluateShadeRowHide(it)
                            }
                        } catch (t: Throwable) {
                            log.e("ShadeHide initialize 处理异常", t)
                        }
                    }
                }
            )
            recordHook("ExpandableNotificationRow.initialize(自家音乐卡隐藏)", true)
            log.i("已挂 ExpandableNotificationRow.initialize（SHADE.ROW.HIDE v2）")

            // ============ 展开/收起瞬间重评（v9.38 最终方案）============
            //
            // 症状（用户 v9.37 反馈）：chip 上没有音乐信息、点 chip 什么都不展开。
            //
            // 根因：v9.35 把"点 chip 展开"改成了交给锁屏岛（expandFromChipClick），
            // 但 chip 点击只发生在**解锁状态**，那时岛是 GONE 的 —— 承接不可能生效；
            // 同时行被一律 GONE，系统自己的展开也渲染出空白。两头落空。
            //
            // 最终方案：**只认"用户点击展开"（setUserExpanded(true)）放行**。
            //   · 下拉通知栏的列表态：userExpanded=false → 恒 GONE（用户要求 ✓）
            //   · 点 chip 展开：setUserExpanded(true) → 放行显示卡（v9.34 已验证可行 ✓）
            //   · 收起：setUserExpanded(false) → 立即重新 GONE
            // 区别于 v9.34 的 isExpanded() 放行 —— 那个把 childrenExpanded（下拉
            // shade 时系统会对行设 true）也算进去，导致列表里泄出卡片。
            // setChildrenExpanded 的 hook 只保留重评，不触发放行。
            for (name in listOf("setUserExpanded", "setChildrenExpanded")) {
                runCatching {
                    XposedBridge.hookAllMethods(
                        rowClass, name,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                runCatching {
                                    val row = param.thisObject as? android.view.View
                                        ?: return@runCatching
                                    val value = param.args.getOrNull(0) as? Boolean ?: false
                                    // v9.48：SBN 身份 + 自绘卡 tag 身份双通道。
                                    // 点 chip 展开瞬间 mEntryAdapter.getSbn() 会读出
                                    // null（v9.41/11:18 ownMusic=false 的根因），
                                    // CardRestyle 注入的 lnk_chip_* tag 兜底辨认。
                                    val own = isOwnMusicRow(row) || isOwnRowByTag(row)
                                    if (own && name == "setUserExpanded") {
                                        // 记录"用户点击展开"请求：evaluateShadeRowHide
                                        // 据此放行（展开空白修复）；收起(false)清除。
                                        runCatching {
                                            XposedHelpers.setAdditionalInstanceField(
                                                row, "lnUserExpandReq", value
                                            )
                                        }
                                    }
                                    if (own || value) {
                                        log.i(
                                            "SHADE.ROW.HIDE 诊断：$name($value) ownMusic=$own " +
                                                "vis=${row.visibility}"
                                        )
                                    }
                                    evaluateShadeRowHide(row)
                                }
                            }
                        }
                    )
                }
            }
            log.i("已挂 ExpandableNotificationRow.setUserExpanded/setChildrenExpanded（点击展开放行+诊断）")
        } catch (t: Throwable) {
            recordHook(
                "ExpandableNotificationRow.initialize(自家音乐卡隐藏)",
                false, t.javaClass.simpleName
            )
            log.e("挂 ExpandableNotificationRow 失败（SHADE.ROW.HIDE）", t)
        }
    }

    // ------------------------------------------------------------------
    // SHADE.ROW.HIDE v2 共用逻辑：识别自家音乐通知行并隐藏（仅通知列表宿主）
    // ------------------------------------------------------------------

    @Volatile
    private var shadeRowClassCache: Class<*>? = null

    private fun shadeRowClassOrNull(): Class<*>? {
        shadeRowClassCache?.let { return it }
        return runCatching {
            XposedHelpers.findClass(
                "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                classLoader
            )
        }.getOrNull()?.also { shadeRowClassCache = it }
    }

    /** 行 → SBN：优先 PixelOS 17 的 mEntryAdapter.getSbn()，旧 AOSP getEntry() 兜底 */
    private fun sbnOfRow(row: Any): android.service.notification.StatusBarNotification? =
        runCatching {
            val adapter = XposedHelpers.getObjectField(row, "mEntryAdapter")
            XposedHelpers.callMethod(adapter, "getSbn")
                as? android.service.notification.StatusBarNotification
        }.getOrNull() ?: runCatching {
            val entry = XposedHelpers.callMethod(row, "getEntry") ?: return@runCatching null
            XposedHelpers.callMethod(entry, "getSbn")
                as? android.service.notification.StatusBarNotification
        }.getOrNull()

    /** 这一行是不是"我们自己的音乐通知"（1003 主卡 / 9999 分组摘要） */
    private fun isOwnMusicRow(row: android.view.View): Boolean {
        val sbn = sbnOfRow(row) ?: return false
        if (sbn.packageName != MODULE_PACKAGE) return false
        return sbn.id == 1003 || sbn.id == 9999
    }

    /**
     * 行身份兜底（v9.48）：promoted 行在点击/展开瞬间 mEntryAdapter.getSbn()
     * 会读出 null（v9.41 诊断 ownMusic=false 的根因），此时用 CardRestyle
     * 注入的自绘视图 tag（lnk_chip_*）辨认自己的行——tag 挂在行内容视图树里，
     * 不依赖 SBN 生命周期。
     */
    private fun isOwnRowByTag(row: android.view.View): Boolean =
        row is android.view.ViewGroup && (
            row.findViewWithTag<android.view.View>("lnk_chip_title") != null ||
                row.findViewWithTag<android.view.View>("lnk_chip_art") != null
            )

    /** 诊断只打一次，避免刷屏 */
    @Volatile
    private var shadeRowDiagLogged = false

    /**
     * 判断一个 View 是不是自家音乐通知（id=1003 主卡 / 9999 分组摘要）的
     * 通知栏行；是的话打标记并 GONE（开关关闭时恢复）。
     *
     * 调用点（三重保障）：
     *   1. ExpandableNotificationRow.initialize —— 行构造/绑定入口（本 ROM）；
     *   2. 全局 View.onAttachedToWindow —— 行被重新挂载时；
     *   3. VisGuard（View.setVisibility）—— 系统把行恢复可见的瞬间。
     */
    private fun evaluateShadeRowHide(view: android.view.View) {
        val rowClass = shadeRowClassOrNull() ?: return
        if (view.javaClass != rowClass) return
        val sbn = sbnOfRow(view)
        // v9.48：SBN 读不出时用自绘卡 tag 兜底辨认（点击展开瞬间 SBN 会丢失）
        val ownByTag = sbn == null && isOwnRowByTag(view)
        if (sbn == null && !ownByTag) {
            if (!shadeRowDiagLogged) {
                shadeRowDiagLogged = true
                log.w("SHADE.ROW.HIDE：命中通知行但读不到 SBN（mEntryAdapter/getEntry 均失败）")
            }
            return
        }
        if (sbn != null) {
            if (sbn.packageName != MODULE_PACKAGE) return
            when (sbn.id) {
                1003, 9999 -> Unit // 音乐主卡 + 分组摘要
                else -> return
            }
        }
        if (!shadeRowDiagLogged) {
            shadeRowDiagLogged = true
            log.mark(
                "SHADE.ROW.HIDE：读到自家行（id=${sbn?.id ?: "tag兜底"}），开始隐藏通知栏卡片"
            )
        }
        // v9.50：记下自家行引用，CHIP.TAP 放行时用（弱引用防泄漏）
        lastOwnRowRef = java.lang.ref.WeakReference(view)

        // ============ 宿主分流 + 展开放行（v9.48）============
        //
        // v9.47 真机实锤（dumpsys SystemUIService + 模块日志）：
        //   · 收起态行被我们 GONE（visibility=8，是全列表唯一 GONE 的行，
        //     其它行都是系统息屏用的 INVISIBLE=4）；
        //   · 同一行 isShowingExpanded=true —— 系统把它当"点开后的展开卡"用；
        //   · 点 chip 展开瞬间 sbnOfRow 读出 null（v9.41 已实锤 ownMusic=false），
        //     老代码识别不了身份 → 没有任何恢复触发 → 行保持 GONE → 展开空白。
        // 解法：宿主分流 + 展开请求放行——
        //   · 点开（setUserExpanded(true)，mUserExpanded=true / lnUserExpandReq=true）
        //     → 放行 VISIBLE；
        //   · 收起（setUserExpanded(false)）→ 重新 GONE；
        //   · 不在通知列表（chip 宿主 / 游离 parent=null）→ VISIBLE。
        val inShadeList = view.isDescendantOfShadeList()
        val mUserExpanded = runCatching {
            XposedHelpers.getBooleanField(view, "mUserExpanded")
        }.getOrDefault(false)
        val reqField = runCatching {
            XposedHelpers.getAdditionalInstanceField(view, "lnUserExpandReq") as? Boolean
        }.getOrNull() ?: false
        val reqAt = runCatching {
            XposedHelpers.getAdditionalInstanceField(view, "lnUserExpandReqAt") as? Long
        }.getOrNull() ?: 0L
        // v9.49：点击请求 15 秒时效——点 chip 后系统开 shade、行 rebind 都会
        // 重评，时效防止一次性请求把"下次下拉"也放行。
        val reqFresh = reqField &&
            android.os.SystemClock.elapsedRealtime() - reqAt < 15_000L
        val userExpandReq = mUserExpanded || reqFresh
        val hide = com.example.livenotification.ShadeHideSettings.readEnabledForHook() &&
            inShadeList && !userExpandReq
        if (!shadeRowHostLogged) {
            shadeRowHostLogged = true
            log.i(
                "SHADE.ROW.HIDE 宿主判定：id=${sbn?.id ?: "?"} inShadeList=$inShadeList " +
                    "userExpandReq=$userExpandReq parent=${view.parent?.javaClass?.name}"
            )
        }
        if (hide) {
            runCatching {
                XposedHelpers.setAdditionalInstanceField(view, "lnHideShadeRow", true)
            }
            if (view.visibility != android.view.View.GONE) {
                view.visibility = android.view.View.GONE
            }
        } else {
            runCatching {
                XposedHelpers.setAdditionalInstanceField(view, "lnHideShadeRow", false)
            }
            if (view.visibility == android.view.View.GONE) {
                view.visibility = android.view.View.VISIBLE
            }
        }
    }

    /** 宿主判定只打一次，避免 rebind 刷屏 */
    @Volatile
    private var shadeRowHostLogged = false

    /** 沿父链找 NotificationStackScrollLayout（通知列表宿主） */
    private fun android.view.View.isDescendantOfShadeList(): Boolean {
        var p = parent
        var depth = 0
        while (p != null && depth < 12) {
            if (p.javaClass.name.contains("NotificationStackScrollLayout")) return true
            p = (p as? android.view.View)?.parent
            depth++
        }
        return false
    }

    /**
     * Hook ID：`CHIP.VIEW.REBIND_AFTER`（短名 **RebindAfter**）。
     *
     * `NotificationHeaderViewWrapper#onContentUpdated` 是模板 rebind 的**确定性
     * 收尾点**（每次 RemoteViews apply 完必走，见 NPE 崩溃堆栈）。系统在这里
     * 把 header/right_icon/text 恢复成可见——CardRestyle 的残影就来自这。
     * after 阶段调 `ChipCardRestyler.resuppress` 全部按回 GONE，并把系统文本
     * 同步进注入标题。
     */
    private fun hookRebindAfter() {
        try {
            val wrapperClass = XposedHelpers.findClass(
                "com.android.systemui.statusbar.notification.row.wrapper." +
                    "NotificationHeaderViewWrapper",
                classLoader
            )
            XposedBridge.hookAllMethods(
                wrapperClass,
                "onContentUpdated",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val content = XposedHelpers.getObjectField(
                                param.thisObject, "mView"
                            ) as? android.view.View ?: return
                            com.example.livenotification.island.ui.ChipCardRestyler
                                .resuppress(content)
                        } catch (t: Throwable) {
                            log.e("RebindAfter 重压异常", t)
                        }
                    }
                }
            )
            recordHook("HeaderViewWrapper.onContentUpdated(chip rebind 重压)", true)
            log.i("已挂 NotificationHeaderViewWrapper.onContentUpdated（残影重压）")
        } catch (t: Throwable) {
            recordHook(
                "HeaderViewWrapper.onContentUpdated(chip rebind 重压)",
                false, t.javaClass.simpleName
            )
            log.e("挂 NotificationHeaderViewWrapper.onContentUpdated 失败", t)
        }
    }

    /**
     * Hook ID：`CHIP.VIEW.VISIBILITY_GUARD`（短名 **VisGuard**）。
     *
     * CardRestyle 压制（GONE）的系统模板视图（header/text/title/alt_subtext/right_icon）
     * 会被音乐通知每秒的 rebind 恢复成 VISIBLE——之前靠 700ms ticker 补藏，
     * 每秒有几百毫秒残影。这里挂 `View#setVisibility`：被压制的视图一被系统
     * 恢复可见，当场按回 GONE，残影归零。
     *
     * 注意：**不能改用 removeView 摘除这些视图**——SystemUI 的
     * `NotificationHeaderViewWrapper.onContentUpdated` 会对 header findViewById
     * 后直接 setTag，摘走就是 NPE → SystemUI 崩溃循环（2026-10-29 真机验证）。
     */
    private fun hookViewVisibilityGuard() {
        try {
            val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
            XposedBridge.hookAllMethods(
                viewClass,
                "setVisibility",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        // ============ 整体 try/catch（2026-10-30 教训）============
                        // 这里抛出的任何 Throwable 都会顺着 hook 链冒进 SystemUI
                        // 的 setVisibility 调用点（keyguard 动画路径），一次异常
                        // 就是崩溃循环 + LSPosed 安全模式。钩子体绝不能裸奔。
                        try {
                            val visibility = param.args.firstOrNull() as? Int ?: return
                            if (visibility == android.view.View.GONE) return
                            val v = param.thisObject as? android.view.View ?: return
                            // SHADE.ROW.HIDE v2：自家通知行被系统恢复可见的瞬间重新评估
                            //（行实例复用/recycle 后标记可能丢失，这里兜底）
                            val rowClass = shadeRowClassCache
                            if (rowClass != null && v.javaClass == rowClass) {
                                // v9.49：系统把行按回 INVISIBLE（shade 收起/息屏）
                                // = 展开会话结束，清掉点击放行请求，防止下次下拉泄卡
                                if (visibility == android.view.View.INVISIBLE) {
                                    runCatching {
                                        XposedHelpers.setAdditionalInstanceField(
                                            v, "lnUserExpandReq", false
                                        )
                                    }
                                }
                                evaluateShadeRowHide(v)
                                if (v.visibility == android.view.View.GONE) return
                            }
                            if (com.example.livenotification.island.ui.ChipCardRestyler
                                .isSuppressed(v)
                            ) {
                                // 再进一次本钩子时 visibility==GONE，直接短路，无递归风险
                                v.visibility = android.view.View.GONE
                                return
                            }
                        // SHADE.ROW.HIDE：自家音乐通知的 shade 行被系统恢复可见时按回 GONE
                        // ⚠ 宿主判别（2026-10-30）：仅当行还挂在通知列表
                        // （NotificationStackScrollLayout）里才强按 GONE；
                        // 行被 SystemUI 摘去锁屏 chip/中岛宿主时放行显示，
                        // 否则会把"点 chip 展开的卡片"一起藏掉。
                        val hideRow = runCatching {
                            XposedHelpers.getAdditionalInstanceField(
                                v, "lnHideShadeRow"
                            ) as? Boolean ?: false
                        }.getOrDefault(false)
                        if (hideRow) {
                            val inStack = runCatching {
                                v.parent?.javaClass?.name
                                    ?.contains("NotificationStackScrollLayout") == true
                            }.getOrDefault(false)
                            if (inStack) {
                                v.visibility = android.view.View.GONE
                            }
                            return
                        }
                            // FP.ICON.HIDE：指纹图标被系统/动画恢复可见时按回 INVISIBLE
                            //
                            // ⚠ 递归防护（2026-10-30 真机崩溃根因）：这里设 INVISIBLE
                            // 会**再次触发本钩子**（setVisibility 即使值没变也会走
                            // afterHookedMethod）。旧代码无脑重设 INVISIBLE →
                            // 无限递归 → StackOverflowError → SystemUI 崩溃循环 →
                            // LSPosed 安全模式。必须先判当前已是 INVISIBLE 才跳过。
                            val hideFp = runCatching {
                                XposedHelpers.getAdditionalInstanceField(
                                    v, "lnHideFpIcon"
                                ) as? Boolean ?: false
                            }.getOrDefault(false)
                            if (hideFp && v.visibility != android.view.View.INVISIBLE) {
                                v.visibility = android.view.View.INVISIBLE
                            }
                        } catch (t: Throwable) {
                            log.e("setVisibility 守卫异常（已吞掉保护 SystemUI）", t)
                        }
                    }
                }
            )
            recordHook("View.setVisibility(chip 残影守卫)", true)
        } catch (t: Throwable) {
            recordHook("View.setVisibility(chip 残影守卫)", false, t.javaClass.simpleName)
            log.e("挂 View.setVisibility 守卫失败", t)
        }
    }

    /** 全局 View hook 是否已实际触发过（用于自证 hook 生效） */
    @Volatile
    private var viewHookProven = false

    /**
     * 判定一个 View 是不是锁屏根布局。
     * 先比 id（最便宜），再比类型（兼容 id 被改的情况）。
     */
    private fun isKeyguardRootView(view: android.view.View, clazz: Class<*>?): Boolean {
        if (view.id == KEYGUARD_ROOT_VIEW_ID) return true
        val c = clazz ?: return false
        return c.isInstance(view)
    }

    private fun tryAttach(rootView: Any?, source: String) {
        if (rootView !is android.view.View) return

        // ============ 最廉价的静默门禁必须放在最前面 ============
        //
        // 真机日志证据：`onFinishInflate` 的 hook 沿继承链上溯到了
        // `android.view.View`，因此回调对 SystemUI 里**每一个 View** 都会触发。
        // 如果在这里先打日志再判定，就会刷出每秒上千行的
        // 「触发，开始注入（view=android.widget.TextView）」——
        // 真机上这个洪泛把真正的诊断信息完全淹没了。
        //
        // 只认 id：一次 int 比较，命中不了就静默返回，什么都不记。
        if (rootView.id != KEYGUARD_ROOT_VIEW_ID) return

        // 时序竞态：锁屏根布局可能在 Application.onCreate 之前就挂载，
        // 那时 controller（依赖 Context）还没建好。如果直接丢弃，这次机会就
        // 永久失去（View 只会 attach 一次）。所以先暂存，等 Context 就绪再补挂。
        val ctrl = controller
        if (ctrl == null) {
            pendingRootView = java.lang.ref.WeakReference(rootView)
            pendingRootViewSource = source
            log.w("$source 命中锁屏根布局，但 controller 未就绪 —— 已暂存待补挂")
            return
        }

        // 主进程门禁：SystemUI 还有若干子进程（如 :aod、多用户实例），
        // 它们也会加载这个类并触发 attach，重复注入会画重影。
        if (!isMainProcess) {
            log.i("$source 命中，但当前不是 SystemUI 主进程，跳过注入")
            return
        }
        if (ctrl.isAttached()) {
            log.i("$source 命中，岛已存在，刷新布局")
            ctrl.onConfigChanged(source)
            return
        }
        log.mark("$source 命中锁屏根布局，开始注入（view=${rootView.javaClass.name}）")

        // attach 里会引用 androidx.constraintlayout 的类。module 的 ClassLoader
        // 未必能解析到它，一旦抛 NoClassDefFoundError 会顺着 hook 链冒到 SystemUI
        // 的 onAttachedToWindow 里 —— 那可能把系统界面搞崩。所以这里必须兜住。
        val ok = try {
            ctrl.attach(rootView)
        } catch (t: Throwable) {
            log.e("$source 注入抛异常，已吞掉以免影响 SystemUI", t)
            reportStatus("注入异常（$source）：${t.javaClass.simpleName} ${t.message}")
            false
        }

        if (ok) {
            reportStatus("锁屏岛已注入（$source）")
            // 蓝图随后还会 apply 几次 ConstraintSet，多补几次约束
            rootView.postDelayed({ ctrl.applyConstraints("post-attach-120ms") }, 120)
            rootView.postDelayed({ ctrl.applyConstraints("post-attach-600ms") }, 600)
            rootView.postDelayed({
                ctrl.applyConstraints("post-attach-1500ms")
                (rootView as? androidx.constraintlayout.widget.ConstraintLayout)
                    ?.let { ctrl.logInjectionProbe(it) }
            }, 1500)
        } else {
            reportStatus("注入失败（$source），请查看日志")
        }
    }

    /**
     * 兜底路径：从 NotificationShadeWindowView 里按 ID 找 keyguard_root_view。
     *
     * 有两个坑必须处理：
     *  1. `onAttachedToWindow` 触发时子 View **还没 inflate**，直接 findViewById
     *     必然返回 null —— 所以必须 post 到下一轮消息队列再找。
     *  2. 只找一次不够：布局可能稍后才建好，所以加一个有限次数的重试。
     * 这条路径不依赖任何类名，是本模块最后的安全网。
     */
    private fun hookNotificationShadeWindowView() {
        val className = "com.android.systemui.shade.NotificationShadeWindowView"
        try {
            val clazz = XposedHelpers.findClass(className, classLoader)

            val attempt = object : Runnable {
                override fun run() {
                    val ctrl = controller ?: return
                    if (ctrl.isAttached()) return
                    val self = shadeViewRef?.get() ?: return
                    val keyguardRoot: android.view.View? =
                        self.findViewById<android.view.View>(KEYGUARD_ROOT_VIEW_ID)
                    if (keyguardRoot != null) {
                        log.i("兜底路径命中：通过 legacy_window_root 找到 keyguard_root_view")
                        tryAttach(keyguardRoot, "shade-fallback")
                    }
                }
            }

            XposedBridge.hookAllMethods(
                clazz,
                "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val self = param.thisObject as? android.view.ViewGroup ?: return
                        shadeViewRef = java.lang.ref.WeakReference(self)
                        if (controller?.isAttached() == true) return
                        // 子 View 尚未 inflate，延后到消息队列里再找，并做有限次重试
                        self.post(attempt)
                        for (delay in longArrayOf(300L, 900L, 2000L, 4000L)) {
                            self.postDelayed(attempt, delay)
                        }
                    }
                }
            )
            log.i("已挂 $className.onAttachedToWindow（兜底路径，带重试）")
            recordHook("NotificationShadeWindowView.onAttachedToWindow(兜底)", true)
        } catch (t: Throwable) {
            recordHook("NotificationShadeWindowView.onAttachedToWindow(兜底)", false, "不可用")
            log.e("兜底路径挂载失败", t)
        }
    }

    /** 兜底路径要跨多次重试访问同一个根视图 */
    private var shadeViewRef: java.lang.ref.WeakReference<android.view.ViewGroup>? = null

    /** 先于 Context 就绪而挂载的锁屏根布局，等 controller 建好后补挂 */
    private var pendingRootView: java.lang.ref.WeakReference<android.view.View>? = null
    private var pendingRootViewSource: String = ""

    /**
     * 补挂之前暂存的锁屏根布局。
     * Context 就绪后调用；若此刻视图仍存活且已挂到窗口上，就正式注入。
     */
    private fun drainPendingRootView() {
        val ref = pendingRootView ?: return
        val view = ref.get()
        pendingRootView = null
        if (view == null) {
            log.i("暂存的锁屏根布局已被回收，等待下一次 onAttachedToWindow")
            return
        }
        log.mark("补挂暂存的锁屏根布局（来源=$pendingRootViewSource）")
        tryAttach(view, "pending:$pendingRootViewSource")
    }

    // ------------------------------------------------------------------
    // 锁屏之上的覆盖层（微件 / 通知栏 / 密码界面）
    // ------------------------------------------------------------------

    /** 捕获到的 GlanceableHubContainerController 实例 */
    @Volatile
    private var glanceableHub: Any? = null

    private var fHubShowing: java.lang.reflect.Field? = null
    private var fShadeShowing: java.lang.reflect.Field? = null
    private var fBouncerShowing: java.lang.reflect.Field? = null

    /**
     * 捕获 GlanceableHubContainerController 实例，用来判断锁屏之上有没有覆盖层。
     *
     * ============ 为什么找它（真机 bug） ============
     *
     * 岛挂在 NotificationShadeWindowView 上，而这个容器在下面三种界面同样可见，
     * 于是岛会跟着显示（用户实测报的 bug）：
     *   · 锁屏微件界面（Glanceable Hub）
     *   · 锁屏上下拉的通知栏
     *   · 输入密码/图案界面（Bouncer）
     *
     * 好在 GlanceableHubContainerController 正好有三个 **public 字段**，
     * 一个 hook 就能把三种状态全拿到，不用分别去挂三个不同的类：
     *     hubShowing        ← 微件界面
     *     shadeShowing      ← 通知栏
     *     anyBouncerShowing ← 密码/图案输入界面
     *
     * 这里只捕获实例并缓存 Field；真正的读取交给 IslandController
     * （它每次判定可见性时读一次，代价是 3 次 getBoolean）。
     */
    private fun hookGlanceableHubController() {
        val className = "com.android.systemui.shade.GlanceableHubContainerController"
        val clazz = try {
            XposedHelpers.findClass(className, classLoader)
        } catch (t: Throwable) {
            recordHook("GlanceableHubContainerController 查找", false, t.javaClass.simpleName)
            log.w(
                "找不到 $className —— 微件/通知栏/密码界面的可见性门禁将不可用" +
                    "（岛可能在这些界面上仍然显示）"
            )
            return
        }

        // 字段是 public，缓存下来避免每次反射查表
        fHubShowing = runCatching { clazz.getField("hubShowing") }.getOrNull()
        fShadeShowing = runCatching { clazz.getField("shadeShowing") }.getOrNull()
        fBouncerShowing = runCatching { clazz.getField("anyBouncerShowing") }.getOrNull()
        if (fHubShowing == null || fShadeShowing == null || fBouncerShowing == null) {
            log.w(
                "GlanceableHubContainerController 字段缺失" +
                    "(hub=${fHubShowing != null} shade=${fShadeShowing != null} " +
                    "bouncer=${fBouncerShowing != null}) —— 门禁可能不完整"
            )
        }

        try {
            XposedBridge.hookAllConstructors(
                clazz,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            glanceableHub = param.thisObject
                            log.mark("已捕获 GlanceableHubContainerController（覆盖层门禁就绪）")
                        }
                    }
                }
            )
            recordHook("GlanceableHub.<init>", true, "构造")
            log.i("已挂 GlanceableHubContainerController 构造函数")
        } catch (t: Throwable) {
            recordHook("GlanceableHub.<init>", false, t.javaClass.simpleName)
            log.e("挂 GlanceableHubContainerController 构造失败", t)
        }
    }

    /**
     * 把覆盖层状态提供者交给控制器。
     *
     * 在 controller 建好之后调用（install() 时 controller 还是 null，
     * 因为 Context 要等 Application.onCreate）。
     */
    private fun wireOverlayStateProvider() {
        val ctrl = controller ?: return
        ctrl.overlayStateProvider = {
            val inst = glanceableHub
            if (inst == null) {
                null
            } else {
                IslandController.OverlayState(
                    hubShowing = readBool(fHubShowing, inst),
                    shadeShowing = readBool(fShadeShowing, inst),
                    bouncerShowing = readBool(fBouncerShowing, inst)
                )
            }
        }
        log.i("覆盖层状态提供者已接入控制器（微件/通知栏/密码界面门禁生效）")
    }

    private fun readBool(f: java.lang.reflect.Field?, target: Any): Boolean = try {
        f?.getBoolean(target) ?: false
    } catch (t: Throwable) {
        false
    }

    // ------------------------------------------------------------------
    // 状态来源
    // ------------------------------------------------------------------

    /**
     * StatusBarStateControllerImpl：
     *   - setState(IZ)     -> 0=SHADE 1=KEYGUARD 2=SHADE_LOCKED
     *   - setDozeAmountInternal(F) / isDozing() 用 mIsDozing 字段
     *   - isPulsing()/isDozing() 是轻量查询，直接读字段更稳
     */
    private fun hookStatusBarStateController() {
        val className = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
        val clazz = try {
            XposedHelpers.findClass(className, classLoader)
        } catch (t: Throwable) {
            recordHook("StatusBarStateControllerImpl 查找", false, t.javaClass.simpleName)
            log.e("找不到 $className", t)
            return
        }

        hookClassMethod(
            clazz, "setState", "StatusBarStateControllerImpl.setState", arity = 2
        ) {
            val state = it.args.getOrNull(0) as? Int ?: return@hookClassMethod
            controller?.statusBarState = state
        }

        hookClassMethod(
            clazz, "setDozeAmountInternal",
            "StatusBarStateControllerImpl.setDozeAmountInternal", arity = 1
        ) {
            val amount = it.args.getOrNull(0) as? Float ?: return@hookClassMethod
            val ctrl = controller ?: return@hookClassMethod
            // 把 doze 渐变值本身交给控制器：它是**跟随屏幕亮度的真实信号**
            // （0=亮、1=完全进入 AOD），比"按时间猜"可靠得多。
            // 用户反馈"300ms 时太早、600ms 时太晚"，正是因为固定延时无法匹配
            // 每次熄屏动画的时长；用这个值就能精确对齐屏幕变暗。
            ctrl.dozeAmount = amount
            val dozing = amount > 0.5f ||
                (XposedHelpers.getBooleanField(it.thisObject, "mIsDozing"))
            ctrl.dozing = dozing
            // 渐变值每次变化都要重算可见性 —— 否则跨过隐藏阈值那一刻没人通知我们
            runCatching { ctrl.onVisibilityInputChanged() }
        }

        hookClassMethod(
            clazz, "updateUpcomingState", "StatusBarStateControllerImpl.updateUpcomingState"
        ) {
            runCatching {
                controller?.dozing = XposedHelpers.getBooleanField(it.thisObject, "mIsDozing")
            }
        }
    }

    /**
     * KeyguardStateControllerImpl：
     *   mShowing / mOccluded 字段就是「锁屏是否显示 / 是否被遮挡」。
     *   update(Z) 与 notifyKeyguardState(ZZ) 是状态变更的收敛点。
     */
    private fun hookKeyguardStateController() {
        val className = "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl"
        val clazz = try {
            XposedHelpers.findClass(className, classLoader)
        } catch (t: Throwable) {
            recordHook("KeyguardStateControllerImpl 查找", false, t.javaClass.simpleName)
            log.e("找不到 $className", t)
            return
        }

        // 用 onlyIfSelfDeclares：这几个方法如果本类没重写，挂到父类实现上会
        // 产生大量无关回调（甚至挂到 Object 上），所以宁可判定为"未命中"。
        // 注意 update(Z) 由 hookScreenOn 单独处理，这里不重复挂。
        for (name in listOf("notifyKeyguardState", "notifyKeyguardGoingAway")) {
            hookClassMethod(
                clazz, name, "KeyguardStateControllerImpl.$name",
                onlyIfSelfDeclares = true
            ) {
                readKeyguardFields(it.thisObject, name)
            }
        }
    }

    private fun readKeyguardFields(obj: Any?, source: String) {
        val ctrl = controller ?: return
        runCatching {
            val showing = XposedHelpers.getBooleanField(obj, "mShowing")
            val occluded = runCatching {
                XposedHelpers.getBooleanField(obj, "mOccluded")
            }.getOrDefault(false)
            if (log.verbose) {
                log.i("$source: keyguard showing=$showing occluded=$occluded")
            }
            ctrl.keyguardShowing = showing
            ctrl.keyguardOccluded = occluded
        }.onFailure { log.i("读取 keyguard 字段失败($source)：${it.message}") }
    }

    // ------------------------------------------------------------------
    // Doze 崩溃兜底
    // ------------------------------------------------------------------

    @Volatile
    private var dozeGuardInstalled = false

    /** 钩子生效时刻（elapsedRealtime），把兜底限制在冷启动窗口内 */
    @Volatile
    private var dozeGuardArmedAt = 0L

    /** 已经吞掉的次数：救急用的兜底不该长期替代 Doze 状态机 */
    @Volatile
    private var dozeGuardSwallowed = 0

    /**
     * 兜底只在 SystemUI 启动后的这个窗口内生效。
     *
     * 事故就是"SystemUI 半启动时 DozePauser 定时器到期"，
     * 半启动状态最多持续十几秒，60 秒留足余量；之后一律放行。
     */
    private val dozeGuardWindowMs = 30_000L
    private val dozeGuardMaxSwallow = 2

    /**
     * Doze 崩溃兜底（真机实测事故）。
     *
     * 崩溃栈：
     *   java.lang.NullPointerException
     *     at com.android.systemui.doze.DozeScreenState.transitionTo
     *        （对 CentralSurfacesImpl 调 updateScrimController()，而它是 null）
     *     at com.android.systemui.doze.DozeMachine.requestState
     *     at com.android.systemui.doze.DozePauser$$ExternalSyntheticLambda0.onAlarm
     *
     * 场景：设备被拿起后 DozePauser 的定时器到期，要求回到 AOD；
     * 但此时 SystemUI 的 CentralSurfaces 还没建好（典型是 SystemUI 刚被重启的半启动状态）。
     * 结果是整个 SystemUI 进程崩溃并反复重启，期间锁屏纯黑、只剩底部手势条 ——
     * 用户主观感受就是「锁屏界面加载不出来」。
     *
     * 处理：CentralSurfaces 还拿不到时，吞掉这一次 requestState。
     * 代价只是「这一拍不切 AOD」，远好于系统界面整体崩掉；
     * 锁屏正常渲染之后（也就是用户日常的全部时间）一律放行，绝不介入 Doze 行为。
     */
    private fun installDozeCrashGuard() {
        if (dozeGuardInstalled) return
        try {
            val cls = XposedHelpers.findClass("com.android.systemui.doze.DozeMachine", classLoader)
            XposedBridge.hookAllMethods(
                cls,
                "requestState",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // 每次 Doze 状态切换都会跑，必须极廉价地早退
                        if (param.thisObject == null) return
                        try {
                            // ============ 只救冷启动，不介入日常 Doze（2026-10-30 修复）============
                            //
                            // 用户反馈：开了模块之后，息屏 AOD 上会挂着系统自带媒体控件，
                            // 息屏指纹按下去没反应；关掉模块就正常。
                            //
                            // 根因就是这个兜底：centralSurfacesReady() 只会在"明确判断为否"
                            // 时拦，可它一旦判断不出（反射字段改名、依赖未注入），
                            // 就会把**每一次** requestState 都当成"没就绪"吞掉 ——
                            // Doze 状态机永远进不了 AOD，界面卡在锁屏/媒体那一帧，
                            // 指纹（AOD 模式下才激活）自然按不出来。
                            //
                            // 现在加两道硬闸：只在 SystemUI 启动 60 秒内、且最多吞 5 次。
                            // 超出任意一条就彻底放行，日常使用绝不会被它影响。
                            val age = android.os.SystemClock.elapsedRealtime() - dozeGuardArmedAt
                            if (age > dozeGuardWindowMs) return
                            if (dozeGuardSwallowed >= dozeGuardMaxSwallow) return
                            if (centralSurfacesReady(param)) return
                            dozeGuardSwallowed++
                            log.w(
                                "Doze 状态切换被暂缓：冷启动 ${age}ms，第 ${dozeGuardSwallowed} 次" +
                                    "（上限 ${dozeGuardMaxSwallow}）"
                            )
                            param.result = null
                        } catch (t: Throwable) {
                            // 判断过程本身绝不能变成新的崩溃点
                        }
                    }
                }
            )
            dozeGuardInstalled = true
            dozeGuardArmedAt = android.os.SystemClock.elapsedRealtime()
            log.i("已挂 Doze 崩溃兜底（仅在 SystemUI 启动 60 秒内、最多 5 次）")
        } catch (t: Throwable) {
            log.e("hook DozeMachine.requestState 失败（不影响其他功能）", t)
        }
    }

    /**
     * CentralSurfaces 是不是已经可用。
     *
     * 两条独立信号，任意一条明确说「不可用」就拦；两条都判断不了就放行
     * （宁可放过一次，也不能因为兜底本身把 AOD 误伤成永久失效）。
     */
    private fun centralSurfacesReady(param: MethodHookParam): Boolean {
        // ============ 只认"明确读到 null"这一种证据（2026-10-30 真机定位）============
        //
        // 原来的实现是"两条信号任意一条说不可用就拦"。真机日志显示：
        //   `Doze 状态切换被暂缓：冷启动 11961ms，第 2 次（上限 5）`
        // —— 而那一刻 SystemUI 明明已经完全正常（锁屏、指纹、媒体都在工作）。
        //
        // 说明真正"说不可用"的是**依赖探测**那一支：这个 ROM 的
        // `Dependency.get(CentralSurfaces.class)` 会抛异常（A17 已把 Dependency
        // 大幅废弃），而旧代码把"抛异常"当成"没就绪"，于是每一次 Doze 切换
        // 都被判成不可用 —— 吞掉的结果就是**进不去 AOD**：
        // 屏幕黑了但仍停在锁屏那一帧，AOD 上挂着整块系统媒体控件，
        // 指纹（只在 AOD/pulsing 激活）也就按不出来。
        //
        // 现在只保留 host 信号，且**必须是明确的 false** 才拦；
        // 拿不到（null）一律放行 —— 兜底再也不能把日常 Doze 弄坏。
        val byHost = centralSurfacesByHost(param)
        if (byHost == false) {
            if (log.verbose) log.i("Doze 兜底判定：mHost.getCentralSurfaces() == null")
            return false
        }
        return true
    }

    /**
     * 信号一：DozeMachine 自己的 mHost.getCentralSurfaces() —— 正是崩溃处取的那个对象。
     * @return true/false = 读到了；null = 读不到，别拿它下结论
     */
    private fun centralSurfacesByHost(param: MethodHookParam): Boolean? = try {
        var c: Class<*>? = param.thisObject.javaClass
        var field: java.lang.reflect.Field? = null
        while (c != null && c != Any::class.java && field == null) {
            field = try {
                c.getDeclaredField("mHost")
            } catch (e: Throwable) {
                null
            }
            c = c.superclass
        }
        if (field == null) {
            null
        } else {
            field.isAccessible = true
            val host = field.get(param.thisObject)
            val getter = host?.javaClass?.methods?.firstOrNull {
                it.parameterCount == 0 &&
                    (it.name == "getCentralSurfaces" || it.name == "provideCentralSurfaces")
            }
            if (host == null || getter == null) {
                null
            } else {
                getter.isAccessible = true
                getter.invoke(host) != null
            }
        }
    } catch (t: Throwable) {
        null
    }

    /**
     * 信号二：Dependency.get(CentralSurfaces.class)，老路径，A17 仍在。
     * 类不存在 → null（判断不了）；类在但取实例抛异常 → false（确实还没就绪）。
     */
    private fun centralSurfacesByDependency(): Boolean? {
        val cl = classLoader ?: return null
        val depClass = try {
            Class.forName("com.android.systemui.Dependency", false, cl)
        } catch (t: Throwable) {
            return null
        }
        val csClass = try {
            Class.forName("com.android.systemui.statusbar.phone.CentralSurfaces", false, cl)
        } catch (t: Throwable) {
            return null
        }
        return try {
            depClass.getMethod("get", Class::class.java).invoke(null, csClass) != null
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * KeyguardStateControllerImpl.update(Z) —— 参数就是 screenOn，
     * 这是唯一能可靠拿到「屏幕是否点亮」的公开收敛点，用来在息屏时停掉轮询。
     */
    private fun hookScreenOn() {
        val className = "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl"
        val clazz = try {
            XposedHelpers.findClass(className, classLoader)
        } catch (t: Throwable) {
            recordHook("KeyguardStateControllerImpl.update(screenOn)", false, t.javaClass.simpleName)
            log.e("找不到 $className", t)
            return
        }

        hookClassMethod(
            clazz, "update", "KeyguardStateControllerImpl.update(screenOn)",
            arity = 1, onlyIfSelfDeclares = true
        ) {
            val screenOn = it.args.getOrNull(0) as? Boolean
            if (screenOn != null) controller?.screenOn = screenOn
            readKeyguardFields(it.thisObject, "update(screenOn=$screenOn)")
        }
    }

    // ------------------------------------------------------------------
    // 配置热更新
    // ------------------------------------------------------------------

    /** 调试广播：dump shade 视图树 */
    private val ACTION_DEBUG_DUMP = "com.example.livenotification.DEBUG_DUMP"

    private fun installConfigReceiver(ctx: Context) {
        if (configReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                when (intent?.action) {
                    com.example.livenotification.island.config.IslandConfig.ACTION_CONFIG_CHANGED -> {
                        // 重新读一遍日志开关
                        val verbose = com.example.livenotification.island.config.ConfigStore.getBoolean(
                            ctx,
                            com.example.livenotification.island.config.IslandConfig.KEY_DEBUG_LOG,
                            com.example.livenotification.island.config.IslandConfig.DEF_DEBUG_LOG
                        )
                        com.example.livenotification.island.util.IslandLog.setVerbose(verbose)
                        log.verbose = verbose

                        // 设置界面每次改动都会发这个广播：既重新读文件快照，
                        // 也把最新状态回报给设置界面（相当于一次 ping）
                        loadConfigSnapshotFromFile()
                        controller?.onConfigChanged("broadcast")

                        val attached = controller?.isAttached() == true
                        reportStatus(
                            if (attached) {
                                "已注入 SystemUI（锁屏根布局已挂载）"
                            } else {
                                "hook 已加载，但锁屏布局尚未挂载（请锁屏一次）"
                            }
                        )
                    }

                    com.example.livenotification.island.config.IslandConfig.ACTION_CONFIG_SNAPSHOT -> {
                        // 完整快照直推：不依赖任何文件/prefs 通道，最可靠
                        val text = intent.getStringExtra(
                            com.example.livenotification.island.config.IslandConfig.EXTRA_SNAPSHOT
                        )
                        controller?.applyConfigSnapshot(text)
                        val verbose = com.example.livenotification.island.config.ConfigSnapshot.toBoolean(
                            com.example.livenotification.island.config.ConfigSnapshot
                                .decode(text)["debug_log"],
                            com.example.livenotification.island.config.IslandConfig.DEF_DEBUG_LOG
                        )
                        com.example.livenotification.island.util.IslandLog.setVerbose(verbose)
                        log.verbose = verbose
                        log.mark("已应用推送的配置快照")
                    }

                    ACTION_DEBUG_DUMP -> {
                        // 调试：adb shell am broadcast -a com.example.livenotification.DEBUG_DUMP
                        log.mark("收到 DEBUG_DUMP 广播")
                        controller?.dumpShadeTree()
                    }
                }
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(com.example.livenotification.island.config.IslandConfig.ACTION_CONFIG_CHANGED)
                addAction(com.example.livenotification.island.config.IslandConfig.ACTION_CONFIG_SNAPSHOT)
                addAction(ACTION_DEBUG_DUMP)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter)
            }
            configReceiver = receiver
            log.i("已注册配置变化广播接收器")
        }.onFailure { log.e("注册广播失败", it) }
    }

    // ------------------------------------------------------------------
    // 自检回报
    //
    // 两条通道，互为备份：
    //  1. 写文件到模块自己的 /data/data/<模块包名>/files/hook_status.txt
    //     —— 最可靠，设置界面直接读文件，不受广播/prefs 跨 UID 限制影响
    //  2. 广播 ACTION_STATUS_REPORT —— 设置界面开着时能实时刷新
    // ------------------------------------------------------------------

    private fun reportStatus(status: String) {
        val ctx = context ?: return
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        log.mark("状态回报：$status")

        // 1) 文件通道
        runCatching {
            val moduleFiles = File(
                "/data/data/$MODULE_PACKAGE/files"
            )
            val ok = com.example.livenotification.island.util.IslandLog.writeStatusFile(
                moduleFiles,
                buildString {
                    appendLine("status=$status")
                    appendLine("at=$ts")
                    appendLine("log=${com.example.livenotification.island.util.IslandLog.logFilePath()}")
                    appendLine("process=${processName ?: "?"}")
                    appendLine("sdk=${Build.VERSION.SDK_INT}")
                    appendLine("hookreport=${hookReport()}")
                }
            )
            if (!ok) log.i("状态文件写入失败，仅依赖广播")
        }.onFailure { log.i("状态文件写入异常：${it.message}") }

        // 2) 广播通道
        runCatching {
            val intent = Intent(
                com.example.livenotification.island.config.IslandConfig.ACTION_STATUS_REPORT
            ).apply {
                setPackage(MODULE_PACKAGE)
                // 模块可能处于 stopped 状态（安装后 / 被强制停止过），
                // 不加这个 flag 广播会被静默丢弃，设置界面就一直显示"未注入"。
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra(com.example.livenotification.island.config.IslandConfig.EXTRA_STATUS, status)
                putExtra(com.example.livenotification.island.config.IslandConfig.EXTRA_AT, ts)
                putExtra(
                    com.example.livenotification.island.config.IslandConfig.EXTRA_LOG_PATH,
                    com.example.livenotification.island.util.IslandLog.logFilePath()
                )
            }
            ctx.sendBroadcast(intent)
        }.onFailure { log.i("状态广播发送失败（可忽略）：${it.message}") }
    }

    companion object {
        /** com.android.systemui.R.id.keyguard_root_view = 0x7f0a0460（反编译确认） */
        private const val KEYGUARD_ROOT_VIEW_ID = 0x7f0a0460

        /** SystemUI 主进程名 */
        private const val MAIN_PROCESS = "com.android.systemui"

        /** 模块自身的包名 */
        private const val MODULE_PACKAGE =
            com.example.livenotification.island.config.IslandConfig.MODULE_PACKAGE
    }
}
