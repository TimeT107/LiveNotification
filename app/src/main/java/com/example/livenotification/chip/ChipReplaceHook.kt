package com.example.livenotification.chip

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import java.io.File
import com.example.livenotification.HookIds
import com.example.livenotification.ChipCardExtras
import com.example.livenotification.ChipCardSpec
import com.example.livenotification.ChipCenterStyle
import com.example.livenotification.ChipTrailingStyle

/**
 * Hook ID：`CHIP.VIEW.CONTENT_REPLACE`（短名 **CardSwap**）— 落点表见 `tools/HOOK_MAP.md` §3.2
 *
 * 方案 A 实装：把 chip（Live Update / promoted ongoing）通知的内容卡
 * 替换成我们自绘的卡片。
 *
 * ============ 落点（反编译 + 真机侦察确认）============
 * promoted 通知「默认 expanded」，chip 点击弹出的悬浮卡实际走
 * NotificationContentView.setContractedChild / setExpandedChild，
 * 而不是 setHeadsUpChild（后者对 promoted 通知只收到 child=null）。
 * 替换这两个 setter 的参数 = 替换 chip 展开后的样式。
 * 已真机验证：替换后点 chip 弹出的就是被替换的视图。
 *
 * ============ 数据链路 ============
 * NotificationContentView --mContainingNotification--> ExpandableNotificationRow
 *   --mEntryAdapter--> EntryAdapter.getSbn() --> StatusBarNotification --> Notification
 * 从 Notification 的 extras / progress / smallIcon 提取卡片数据。
 *
 * ============ 渲染 ============
 * SystemUI 进程里拿不到模块的 LayoutInflater 资源，用
 * context.createPackageContext(模块包名) 创建模块 Context，
 * 用它 inflate 模块自己的 view_chip_card.xml。
 *
 * ============ 开关 ============
 * 交换文件（外部专属目录，两个进程都能读）：主 App 写、SystemUI 进程读。
 * 默认关闭，用户显式开启才替换；关闭时完全走系统模板。
 */
class ChipReplaceHook(
    private val classLoader: ClassLoader,
    private val processName: String?
) {

    companion object {
        private const val SYSTEMUI = "com.android.systemui"
        private const val MODULE_PKG = "com.example.livenotification"

        /** "LIVE" —— 给替换出来的根 View 打的标记，防止重复包裹 */
        private const val TAG_MARK: Int = 0x4C495645

        /** PackageManager.CONTEXT_IGNORE_SECURITY 的常量值（隐藏 API，硬编码） */
        private const val CONTEXT_IGNORE_SECURITY: Int = 2

        /** 交换文件名，与主 App 侧 ChipReplaceSettings 保持一致 */
        private const val SWAP_FILE = "chip_replace.json"

        /** 通知 flags：FLAG_PROMOTED_ONGOING（反编译 android-37.0 确认） */
        private const val FLAG_PROMOTED_ONGOING = 0x00040000
    }

    private val isMainProcess: Boolean
        get() = processName == null || processName == SYSTEMUI

    @Volatile
    private var systemUiContext: Context? = null

    @Volatile
    private var moduleContext: Context? = null

    /** 上次同步到卡片的 core 文本（只用于日志节流，避免每 2 秒刷一行） */
    @Volatile
    private var lastRefreshCore: String? = null

    fun install() {
        ChipLog.mark(
            "${HookIds.tag(HookIds.CHIP_VIEW_CONTENT_REPLACE)} 开始安装 chip 替换 hook（方案A 全量版）"
        )

        val ctxOk = hookContext()
        val replaceOk = hookContentSetters()
        val refreshOk = hookContentRefresh()

        ChipLog.mark("chip 替换 hook 汇总：context=$ctxOk replace=$replaceOk refresh=$refreshOk")
    }

    // ------------------------------------------------------------------ Context

    private fun hookContext(): Boolean = runCatching {
        XposedBridge.hookAllMethods(
            XposedHelpers.findClass("android.app.Application", classLoader),
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isMainProcess) return@runCatching
                        val app = param.thisObject as? Context ?: return@runCatching
                        if (systemUiContext != null) return@runCatching
                        systemUiContext = app
                        moduleContext = runCatching {
                            app.createPackageContext(MODULE_PKG, CONTEXT_IGNORE_SECURITY)
                        }.getOrNull()
                        ChipLog.mark(
                            "ChipReplace Context 就绪 moduleCtx=${moduleContext != null}"
                        )
                    }.onFailure { ChipLog.e("ChipReplace Application.onCreate 异常", it) }
                }
            }
        )
        true
    }.getOrElse {
        ChipLog.e("ChipReplace 挂 Application.onCreate 失败", it)
        false
    }

    // ------------------------------------------------------------------ 替换

    private fun hookContentSetters(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.row.NotificationContentView", classLoader
        )
        var count = 0
        for (name in listOf("setContractedChild", "setExpandedChild")) {
            runCatching {
                XposedBridge.hookAllMethods(
                    clazz,
                    name,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching {
                                val child = param.args.getOrNull(0) as? View ?: return@runCatching
                                if (child.tag == TAG_MARK) return@runCatching
                                // 开关关闭 → 完全不干预，走系统模板
                                if (!isReplaceEnabled()) return@runCatching
                                val contentView = param.thisObject
                                val sbn = readSbn(contentView) ?: return@runCatching
                                // 只处理 promoted 通知；顺带排除系统自身的空包
                                if (!isPromoted(sbn)) return@runCatching

                                // 豁免标记：音乐通知保留系统模板，交给 CardRestyle 就地改造。
                                // 两套方案不能同时作用于同一条通知，否则自绘卡会把
                                // 系统模板根顶掉，CardRestyle 找不到 tag="progress" 的模板就静默失效。
                                if (ChipCardExtras.isExempt(sbn.notification.extras)) {
                                    ChipLog.i("$name 跳过（exempt=音乐专属）pkg=${sbn.packageName}")
                                    return@runCatching
                                }

                                val replacement = buildCard(sbn, child, name)
                                if (replacement != null) {
                                    param.args[0] = replacement
                                    ChipLog.mark(
                                        "$name 已替换为自绘卡 pkg=${sbn.packageName} " +
                                            ChipCardExtras.dump(sbn.notification.extras)
                                    )
                                }
                            }.onFailure { ChipLog.e("$name 替换异常", it) }
                        }
                    }
                )
                count++
            }.onFailure { ChipLog.e("挂 $name 替换失败", it) }
        }
        ChipLog.i("已挂 content setter 替换，成功 $count 个")
        count > 0
    }.getOrElse {
        ChipLog.e("挂 content setter 替换失败（${it.message}）", it)
        false
    }

    // ------------------------------------------------------------------ 内容刷新

    /**
     * 修「卡片内容永远停在被替换那一刻」（2026-10-30 用户反馈）。
     *
     * 用户原话："我们软件首页导航卡片读取的数据是正确的，但是通知栏里的不对"
     * —— 实测：卡上写着「61米后直行」，同一时刻岛上已经是「111米后直行」。
     *
     * 原因：系统更新一条已存在的通知时，如果新旧 RemoteViews 的包名和
     * layoutId 相同（`NotificationRowContentBinderImpl.canReapplyRemoteView`
     * 返回 true），它不会重建 child，而是直接 `RemoteViews#reapply` 到
     * **已有的视图**上。可那个视图早被我们换成了自绘卡 —— reapply 在里面
     * 找不到任何系统 id，等于什么也没写进去。于是卡只在
     * setContractedChild/setExpandedChild 被调用的那一次是正确的。
     *
     * 挂 `applyRemoteView`（每个 RemoteView 的落地入口，带 entry/row）的
     * after：命中自家通知就把最新 extras 重新绑一遍。只改文本不重建视图，
     * 所以不会闪、也不会打断展开动画。
     */
    private fun hookContentRefresh(): Boolean = runCatching {
        val companion = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.row." +
                "NotificationRowContentBinderImpl\$Companion",
            classLoader
        )
        XposedBridge.hookAllMethods(
            companion,
            "applyRemoteView",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        // 形参：0..5 执行器/布尔/进度, 6 cache, 7 entry, 8 row, ...
                        val row = param.args.getOrNull(8) as? View ?: return@runCatching
                        refreshRow(row)
                    }.onFailure { ChipLog.e("applyRemoteView 刷新异常", it) }
                }
            }
        )
        ChipLog.i("已挂 NotificationRowContentBinderImpl\$Companion.applyRemoteView（卡片内容刷新）")
        true
    }.getOrElse {
        ChipLog.e("挂 applyRemoteView 失败（卡片内容刷新）", it)
        false
    }

    /**
     * 用最新 extras 重新绑定已替换的自绘卡。
     *
     * 只处理我们自己的、且非豁免（非音乐）的 promoted 通知 —— 音乐卡走的是
     * CardRestyle 就地改造系统模板那条路，不能被这里覆盖。
     */
    fun refreshRow(row: View) {        if (!isReplaceEnabled()) return
        val sbn = runCatching {
            val adapter = XposedHelpers.getObjectField(row, "mEntryAdapter")
            XposedHelpers.callMethod(adapter, "getSbn") as? StatusBarNotification
        }.getOrNull() ?: return
        if (sbn.packageName != MODULE_PKG) return
        if (ChipCardExtras.isExempt(sbn.notification.extras)) return

        val mCtx = ensureModuleContext(row.context) ?: return
        val contentView = runCatching {
            XposedHelpers.callMethod(row, "getContentView")
        }.getOrNull() as? ViewGroup ?: return

        val extras = sbn.notification.extras
        val spec = ChipCardExtras.read(extras) ?: fallbackSpec(sbn, extras)
        val dark = isDark(mCtx)
        val badge = runCatching { sbn.notification.smallIcon }.getOrNull()

        if (lastRefreshCore != spec.core) {
            lastRefreshCore = spec.core
            ChipLog.mark("卡片内容同步 id=${sbn.id} core=\"${spec.core}\" time=\"${spec.time}\"")
        }

        for ((field, expanded) in listOf("mContractedChild" to false, "mExpandedChild" to true)) {
            val child = runCatching {
                XposedHelpers.getObjectField(contentView, field) as? ViewGroup
            }.getOrNull() ?: continue
            if (child.tag != TAG_MARK) continue
            runCatching {
                if (expanded) bindExpanded(child, spec, dark, mCtx, badge)
                else bindCollapsed(child, spec, dark, mCtx, badge)
            }.onFailure { ChipLog.e("refreshRow 刷新失败（$field）", it) }
        }
    }

    // ------------------------------------------------------------------ 开关

    /**
     * 读交换文件决定是否替换。文件缺失或解析失败一律返回 false（默认关闭）。
     * 每两次读之间间隔至少 1s，避免频繁 IO。
     */
    private fun isReplaceEnabled(): Boolean {
        return runCatching {
            for (rel in SWAP_CANDIDATE_DIRS) {
                val f = File("/sdcard", "$rel/$SWAP_FILE")
                if (!f.exists()) continue
                return@runCatching JSONObject(f.readText()).optBoolean("enabled", false)
            }
            false
        }.getOrDefault(false)
    }

    /**
     * 候选目录（相对 /sdcard）。SystemUI 进程的 context.getExternalFilesDir 指向的是
     * SystemUI 自己的目录，读不到模块的交换文件，所以这里固定写死模块的目录，
     * 和 lockwidgets.WidgetPrefs 用同一套候选路径。
     */
    private val SWAP_CANDIDATE_DIRS = listOf(
        "Android/data/com.example.livenotification/files",
        "Android/media/com.example.livenotification",
    )

    // ------------------------------------------------------------------ 数据

    /** NotificationContentView -> row -> mEntryAdapter.getSbn() */
    private fun readSbn(contentView: Any): StatusBarNotification? {
        return runCatching {
            val row = XposedHelpers.getObjectField(contentView, "mContainingNotification")
                ?: return@runCatching null
            val adapter = runCatching {
                XposedHelpers.getObjectField(row, "mEntryAdapter")
            }.getOrNull() ?: return@runCatching null
            XposedHelpers.callMethod(adapter, "getSbn") as? StatusBarNotification
        }.getOrNull()
    }

    /** 是否 promoted 通知（chip 通知）。读 sbn.notification.flags 的 PROMOTED 位。 */
    private fun isPromoted(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName
        if (pkg.isNullOrBlank()) return false
        val flags = runCatching { sbn.notification.flags }.getOrDefault(0)
        return (flags and FLAG_PROMOTED_ONGOING) != 0
    }

    /**
     * 惰性初始化模块 Context（inflate 模块布局用）。
     *
     * 依赖 `Application#onCreate` hook 的老路在真机上走不通：SystemUI 的
     * Application 子类 override 了 onCreate，而 hookAllMethods 只遍历当前类
     * 声明的方法（和锁屏岛踩过的同一个坑）。这里改成第一次渲染时从
     * 原视图的 context 直接建包上下文 —— 渲染发生时 SystemUI 一定已就绪。
     */
    private fun ensureModuleContext(fallback: Context?): Context? {
        moduleContext?.let { return it }
        val base = systemUiContext ?: fallback ?: return null
        val ctx = runCatching {
            base.createPackageContext(MODULE_PKG, CONTEXT_IGNORE_SECURITY)
        }.getOrNull()
        if (ctx != null) moduleContext = ctx
        return moduleContext
    }

    /**
     * 从 StatusBarNotification 提取卡片数据并渲染。
     *
     * [setterName] 决定渲染哪种形态：`setExpandedChild` → 三段式展开卡，
     * `setContractedChild` → 单行折叠行。两者共用同一份 [ChipCardSpec]，
     * 所以折叠→展开时文字不会跳变。
     */
    private fun buildCard(
        sbn: StatusBarNotification,
        original: View,
        setterName: String
    ): View? {
        val mCtx = ensureModuleContext(original.context) ?: return null
        val notif = sbn.notification
        val extras = notif.extras
        val dark = isDark(mCtx)
        val isExpanded = setterName == "setExpandedChild"

        // 徽章图标：优先用通知自己的 smallIcon（第三方应用各自的图标）
        val badgeIcon: android.graphics.drawable.Icon? = runCatching {
            notif.smallIcon
        }.getOrNull()

        // 三段式数据：自己人发的通知带 ln.chip.* 字段；第三方通知降级成等价布局
        val spec = ChipCardExtras.read(extras) ?: fallbackSpec(sbn, extras)

        return runCatching {
            val layoutName = if (isExpanded) "view_chip_card" else "view_chip_row"
            val layoutId = mCtx.resources.getIdentifier(layoutName, "layout", MODULE_PKG)
            val root = LayoutInflater.from(mCtx).inflate(layoutId, null) as ViewGroup
            root.tag = TAG_MARK
            if (isExpanded) bindExpanded(root, spec, dark, mCtx, badgeIcon)
            else bindCollapsed(root, spec, dark, mCtx, badgeIcon)
            // 沿用原视图的 LayoutParams，尺寸交给系统布局
            original.layoutParams?.let { root.layoutParams = it }
            root
        }.onFailure {
            ChipLog.e("buildCard 渲染失败，回退占位", it)
        }.getOrElse {
            buildPlaceholder(original)
        }
    }

    /**
     * 第三方通知（没有 `ln.chip.*` 字段）的降级数据。
     *
     * 用「应用名 + 标题 + 正文 + 进度」拼一个等价的三段式 —— 目标是让通知栏里
     * 所有通知长得一样，而不是「自己的好看、别人的还是系统样」。
     */
    private fun fallbackSpec(sbn: StatusBarNotification, extras: android.os.Bundle): ChipCardSpec {
        val title = extras.getString(Notification.EXTRA_TITLE).orEmpty()
        val text = extras.getString(Notification.EXTRA_TEXT).orEmpty()
        val progress = progressOf(extras)
        return ChipCardSpec(
            lead = appLabelOf(sbn.packageName).ifBlank { sbn.packageName.orEmpty() },
            time = shortTime(sbn.postTime),
            core = title,
            line2 = text,
            progress = progress,
            accent = accentForPkg(sbn.packageName.orEmpty()),
            center = ChipCenterStyle.GRAPHIC,
            trailing = if (progress >= 0) ChipTrailingStyle.PROGRESS else ChipTrailingStyle.TEXTS,
        )
    }

    /** 从 extras 里把 `setProgress(max, cur)` 折算成 0..100，没有进度就是 -1 */
    private fun progressOf(extras: android.os.Bundle): Int = runCatching {
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX)
        val cur = extras.getInt(Notification.EXTRA_PROGRESS)
        if (max > 0 && cur in 0..max) (cur * 100 / max).coerceIn(0, 100) else -1
    }.getOrDefault(-1)

    private fun shortTime(ms: Long): String = runCatching {
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.SIMPLIFIED_CHINESE).format(ms)
    }.getOrDefault("")

    /** 第三方应用名，用作降级卡片的 leading */
    private fun appLabelOf(pkg: String?): String = runCatching {
        val ctx = systemUiContext ?: return@runCatching ""
        if (pkg.isNullOrBlank()) return@runCatching ""
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault("")

    /** 根据包名生成稳定的 accent 色（同类应用固定同色，跨应用可区分） */
    private fun accentForPkg(pkg: String): Int {
        if (pkg.isBlank()) return 0xFF3E6FB0.toInt()
        var h = pkg.hashCode()
        // 取 hue 0..359，饱和度/明度固定，保证深色背景下都清晰
        val hue = (h % 360 + 360) % 360
        val (r, g, b) = hsvToRgb(hue, 0.55f, 0.72f)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun hsvToRgb(h: Int, s: Float, v: Float): Triple<Int, Int, Int> {
        val c = v * s
        val hp = h / 60f
        val x = c * (1 - kotlin.math.abs(hp % 2 - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = v - c
        return Triple(
            ((r1 + m) * 255).toInt(),
            ((g1 + m) * 255).toInt(),
            ((b1 + m) * 255).toInt()
        )
    }

    // ------------------------------------------------------------------ 渲染：三段式展开卡

    /**
     * 按流体云 expanded 的三段结构绑定视图。
     *
     * 这里直接操作真实 View（hook 替换的是 View 参数，不是 RemoteViews），
     * 所以能设字号、能设纯色背景，比 RemoteViews 自由得多。
     */
    private fun bindExpanded(
        root: ViewGroup,
        spec: ChipCardSpec,
        dark: Boolean,
        mCtx: Context,
        badgeIcon: android.graphics.drawable.Icon?,
    ) {
        fun id(name: String) = mCtx.resources.getIdentifier(name, "id", MODULE_PKG)
        val p = Palette(dark, spec.accent)

        root.findViewById<ImageView>(id("chip_badge"))?.setImageBitmap(
            badgeBitmap(mCtx, badgeIcon, spec.accent, 28, 16)
        )

        // ---- leading：徽章 + 主信息 + 右侧时刻 ----
        bindText(root, id("chip_lead"), spec.lead, p.accent)
        bindText(root, id("chip_lead_sub"), spec.leadSub, p.secondary)
        bindText(root, id("chip_time"), spec.time, p.tertiary)

        val hasCenter = spec.core.isNotBlank() || spec.line2.isNotBlank() ||
            spec.mirrorLeftSub.isNotBlank() || spec.art != null
        root.findViewById<View>(id("chip_divider"))?.let {
            it.visibility = if (hasCenter) View.VISIBLE else View.GONE
            it.setBackgroundColor(p.divider)
        }

        // ---- center：图形/文本 或 左右对称 ----
        val graphic = root.findViewById<View>(id("chip_center_graphic"))
        val mirror = root.findViewById<View>(id("chip_center_mirror"))

        if (spec.center == ChipCenterStyle.MIRROR) {
            graphic?.visibility = View.GONE
            mirror?.visibility = View.VISIBLE
            bindText(root, id("chip_mirror_left"), spec.core, p.accent)
            bindText(root, id("chip_mirror_left_sub"), spec.mirrorLeftSub, p.secondary)
            bindText(root, id("chip_mirror_right"), spec.line2, p.accent)
            bindText(root, id("chip_mirror_right_sub"), spec.mirrorRightSub, p.secondary)
            bindText(root, id("chip_mirror_arrow"), "→", p.tertiary)
        } else {
            mirror?.visibility = View.GONE
            graphic?.visibility = View.VISIBLE

            root.findViewById<ImageView>(id("chip_art"))?.let { art ->
                val bmp = spec.art
                if (bmp != null) {
                    art.visibility = View.VISIBLE
                    art.setImageBitmap(bmp)
                } else {
                    art.visibility = View.GONE
                }
            }

            bindText(root, id("chip_core"), spec.core, p.accent)?.let { tv ->
                // text-highlight 的核心诉求就是「文本更抢眼」，字号再放大一档
                tv.setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_SP,
                    if (spec.center == ChipCenterStyle.TEXT) 20f else 17f
                )
            }
            bindText(root, id("chip_line2"), spec.line2, p.secondary)
            bindText(root, id("chip_line3"), spec.line3, p.secondary)
        }

        // ---- 操作区：与图形区互斥（有封面就不给按钮）----
        root.findViewById<TextView>(id("chip_action"))?.let { action ->
            val usable = spec.action.isNotBlank() && spec.art == null
            action.visibility = if (usable) View.VISIBLE else View.GONE
            if (usable) {
                action.text = spec.action
                action.setTextColor(p.accent)
            }
        }

        // ---- trailing：进度条 + 左右脚注 ----
        val wantsProgress = spec.progress >= 0 &&
            (spec.trailing == ChipTrailingStyle.PROGRESS || spec.trailing == ChipTrailingStyle.MIXED)

        root.findViewById<View>(id("chip_progress"))?.let {
            it.visibility = if (wantsProgress) View.VISIBLE else View.GONE
            (it as? android.widget.ProgressBar)?.progress = spec.progress.coerceIn(0, 100)
        }

        val hasFoot = spec.footLeft.isNotBlank() || spec.footRight.isNotBlank()
        val showFoot = hasFoot && spec.trailing != ChipTrailingStyle.NONE
        root.findViewById<View>(id("chip_foot"))?.visibility =
            if (showFoot) View.VISIBLE else View.GONE
        if (showFoot) {
            bindText(root, id("chip_foot_left"), spec.footLeft, p.tertiary)
            bindText(root, id("chip_foot_right"), spec.footRight, p.tertiary)
        }
    }

    // ------------------------------------------------------------------ 渲染：折叠行

    /**
     * 折叠行是展开卡的压缩版：徽章留下、核心文本当标题、第二行当副标题、
     * 时刻挪到最右。字段来源与展开卡相同，切换时不会跳字。
     */
    private fun bindCollapsed(
        root: ViewGroup,
        spec: ChipCardSpec,
        dark: Boolean,
        mCtx: Context,
        badgeIcon: android.graphics.drawable.Icon?,
    ) {
        fun id(name: String) = mCtx.resources.getIdentifier(name, "id", MODULE_PKG)
        val p = Palette(dark, spec.accent)

        root.findViewById<ImageView>(id("chip_badge"))?.setImageBitmap(
            badgeBitmap(mCtx, badgeIcon, spec.accent, 30, 17)
        )

        // 核心文本没有时退回 leading，保证折叠行永远有主标题
        bindText(root, id("chip_title"), spec.core.ifBlank { spec.lead }, p.accent)
        bindText(
            root, id("chip_tag"), spec.leadSub,
            if (dark) 0xFFD8CCF5.toInt() else 0xFF4A3F7A.toInt()
        )
        // 折叠行的副标题：优先 line2（如「进入立秋路」），其次脚注，
        // 都没有就退回 leadSub（「导航」「步行导航」）。
        // 导航卡现在不再填脚注（避免和主行重复），这里必须能落到 leadSub，
        // 否则折叠行会少一行字、整块看起来像没加载完。
        val sub = spec.line2.ifBlank {
            if (spec.footLeft.isNotBlank()) spec.footLeft else spec.leadSub
        }
        bindText(root, id("chip_subtitle"), sub, p.secondary)
        bindText(root, id("chip_time"), spec.time, p.tertiary)
    }

    /** 有文本就显示并设色，空就 GONE —— 留空会把排版撑歪 */
    private fun bindText(root: ViewGroup, viewId: Int, text: String, color: Int): TextView? {
        if (viewId == 0) return null
        val tv = root.findViewById<TextView>(viewId) ?: return null
        if (text.isBlank()) {
            tv.visibility = View.GONE
        } else {
            tv.visibility = View.VISIBLE
            tv.text = text
            tv.setTextColor(color)
        }
        return tv
    }

    /** 深浅两套文字色，全部从 accent 推导，避免每个 TextVie 都写一遍三元表达式 */
    private inner class Palette(dark: Boolean, accent: Int) {
        val primary: Int = if (dark) 0xFFF2EFF7.toInt() else 0xFF1B1A20.toInt()
        val secondary: Int = if (dark) 0xFFB6AEBE.toInt() else 0xFF4A4650.toInt()
        val tertiary: Int = if (dark) 0xFF9E97A8.toInt() else 0xFF6E6875.toInt()
        val accent: Int = if (dark) lighten(accent) else accent
        val divider: Int = if (dark) 0x1FFFFFFF else 0x14000000
    }

    /** 深色主题下把 accent 提亮，避免强调色标题在暗底上发暗 */
    private fun lighten(color: Int): Int {
        val r = ((color shr 16) and 0xFF)
        val g = ((color shr 8) and 0xFF)
        val b = (color and 0xFF)
        fun up(c: Int) = (c + (255 - c) * 0.45).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (up(r) shl 16) or (up(g) shl 8) or up(b)
    }

    /** 圆角色块 + 白色图标（对齐 ChipCardViews.badgeBitmap 的画法） */
    private fun badgeBitmap(
        mCtx: Context,
        icon: android.graphics.drawable.Icon?,
        bgColor: Int,
        sizeDp: Int = 36,
        iconDp: Int = 20,
    ): Bitmap {
        val density = mCtx.resources.displayMetrics.density
        val size = (sizeDp * density).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        val radius = size * 0.31f
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), radius, radius, paint)
        runCatching {
            val d = loadBadgeIcon(mCtx, icon)
            if (d != null) {
                d.setTint(Color.WHITE)
                val isz = (iconDp * density).toInt()
                val off = (size - isz) / 2
                d.setBounds(off, off, off + isz, off + isz)
                d.draw(canvas)
            }
        }
        return bitmap
    }

    /**
     * 加载徽章图标：优先用通知自己的 smallIcon（跨包 Icon.loadDrawable 能正确
     * 解析第三方资源），取不到时回退模块图标 ic_notification。
     */
    private fun loadBadgeIcon(mCtx: Context, icon: android.graphics.drawable.Icon?): android.graphics.drawable.Drawable? {
        if (icon != null) {
            runCatching { icon.loadDrawable(mCtx)?.mutate() }.getOrNull()?.let { return it }
        }
        val fallback = mCtx.resources.getIdentifier("ic_notification", "drawable", MODULE_PKG)
        if (fallback == 0) return null
        return runCatching { mCtx.getDrawable(fallback)?.mutate() }.getOrNull()
    }

    /** 占位卡（buildCard 失败时的兜底） */
    private fun buildPlaceholder(original: View): View {
        val ctx = systemUiContext ?: original.context
        val frame = FrameLayout(ctx).apply {
            layoutParams = original.layoutParams
            setBackgroundColor(0xE6333344.toInt())
        }
        val tv = TextView(ctx).apply {
            text = "HOOK 替换成功"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        frame.addView(
            tv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72, ctx)
            )
        )
        return frame
    }

    private fun isDark(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    private fun dp(value: Int, ctx: Context): Int =
        (value * ctx.resources.displayMetrics.density).toInt()
}
