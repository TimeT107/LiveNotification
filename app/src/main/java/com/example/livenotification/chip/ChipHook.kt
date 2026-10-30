package com.example.livenotification.chip

import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Hook ID：本类是一个**落点集合**，共 7 个侦察点（短名前缀 Probe）——
 * `CHIP.INFRA.APP_CTX`、`CHIP.ENTRY.HU_UPDATE`、`CHIP.ENTRY.HU_PIN`、
 * `CHIP.ENTRY.CHIP_CLICK`、`CHIP.ENTRY.PROMOTED_FLAG`、`CHIP.VIEW.EXPANSION`、
 * `CHIP.VIEW.CONTENT_OBSERVE`。落点表见 `tools/HOOK_MAP.md` §3.1
 *
 * chip（Live Update 状态栏胶囊）的实验性定位 hook。
 *
 * ============ 为什么存在 ============
 * 目标：搞清楚「点状态栏 chip 之后弹出来的那张卡」到底由 SystemUI 的哪条链路、
 * 哪个类、哪个方法渲染，为后续「hook 改展开样式」提供精确落点。
 *
 * 本类是**纯侦察**：所有 hook 只打日志、只 dump 对象信息，
 * 绝不 setResult、绝不改参数、绝不替换视图 —— 不改变系统任何行为。
 * 这样即便类名/方法名和这台设备（OPPO/PixelOS 定制）有出入，
 * 也只会「打不到日志」，不会搞崩 SystemUI。
 *
 * ============ 反编译确认的链路（AOSP sdk37）============
 * chip 点击 → OngoingActivityChip ClickBehavior=ShowHeadsUpNotification
 *   → HeadsUpCoordinator$attach$3$1.emit(notifKey)  [flow collector]
 *   → 构造 HeadsUpCoordinator$PostedEntry(headsUp=true)
 *   → 通知 collection pipeline → HeadsUpManagerImpl.updateNotification(key, PinnedStatus)
 *   → ExpandableNotificationRow 变成 HU 行（标准 View 层，非 chip 的 Compose 层）
 * 所以「展开后的样式」= ExpandableNotificationRow 渲染的 contentView。
 *
 * 本类顺着这条链在三个层次埋点：
 *   1. 入口：HeadsUpManagerImpl.updateNotification / setEntryPinned（chip 点击后必经）
 *   2. 视图：ExpandableNotificationRow 的 onExpansionChanged / setUserExpanded
 *   3. 数据：NotificationEntry 的 promoted 标志（确认通知到底有没有拿到 chip 资格）
 */
class ChipHook(
    private val classLoader: ClassLoader,
    private val processName: String?
) {

    companion object {
        private const val SYSTEMUI = "com.android.systemui"
    }

    private val isMainProcess: Boolean
        get() = processName == null || processName == SYSTEMUI

    private var context: Context? = null

    // ------------------------------------------------------------------ 安装

    fun install() {
        ChipLog.mark("开始安装 chip 实验性定位 hook（sdk=${android.os.Build.VERSION.SDK_INT} 进程=${processName ?: "?"}）")

        val ctxOk = hookContext()
        val updateOk = hookUpdateNotification()
        val pinnedOk = hookSetEntryPinned()
        val emitOk = hookChipEmit()
        val rowOk = hookExpandableRow()
        val promotedOk = hookPromotedFlag()
        val contentSetterOk = hookContentSetters()

        ChipLog.mark(
            "chip hook 汇总：context=$ctxOk updateNotification=$updateOk setEntryPinned=$pinnedOk " +
                "chipEmit=$emitOk row=$rowOk promotedFlag=$promotedOk contentSetters=$contentSetterOk"
        )
    }

    // ------------------------------------------------------------------ Context

    /** 拿 SystemUI 的 Application Context，用来初始化独立日志文件 */
    private fun hookContext(): Boolean = runCatching {
        XposedBridge.hookAllMethods(
            XposedHelpers.findClass("android.app.Application", classLoader),
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!isMainProcess) return@runCatching
                        val app = param.thisObject as? Context ?: return@runCatching
                        if (context != null) return@runCatching
                        context = app
                        ChipLog.init(java.io.File(app.filesDir, "livechip"))
                        ChipLog.mark("Context 就绪，日志：${ChipLog.logFilePath()}")
                    }.onFailure { ChipLog.e("Application.onCreate 回调异常", it) }
                }
            }
        )
        ChipLog.i("已挂 Application.onCreate（等待 Context）")
        true
    }.getOrElse {
        ChipLog.e("挂 Application.onCreate 失败", it)
        false
    }

    // ------------------------------------------------------------------ 入口层

    /**
     * chip 点击后通知真正变成 HU 的关键方法。
     * 参数：key（通知 key）、PinnedStatus。
     * 这是「点 chip → 弹卡」链路里最靠近视图的一环，用来确认链路是否真的走到了。
     */
    private fun hookUpdateNotification(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl", classLoader
        )
        XposedBridge.hookAllMethods(
            clazz,
            "updateNotification",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val key = param.args.getOrNull(0)?.toString() ?: "?"
                        val pinned = param.args.getOrNull(1)?.let { describePinnedStatus(it) } ?: "?"
                        ChipLog.mark("HU.updateNotification key=$key pinned=$pinned")
                    }.onFailure { ChipLog.e("updateNotification 回调异常", it) }
                }
            }
        )
        ChipLog.i("已挂 HeadsUpManagerImpl.updateNotification")
        true
    }.getOrElse {
        ChipLog.e("挂 updateNotification 失败", it)
        false
    }

    /** pin 状态变化：chip 点击会把它 pin 起来，是另一条旁证 */
    private fun hookSetEntryPinned(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl", classLoader
        )
        XposedBridge.hookAllMethods(
            clazz,
            "setEntryPinned",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val entry = param.args.getOrNull(0)
                        val pinned = param.args.getOrNull(1)?.let { describePinnedStatus(it) } ?: "?"
                        ChipLog.mark("HU.setEntryPinned entry=${entry?.javaClass?.simpleName} pinned=$pinned")
                    }.onFailure { ChipLog.e("setEntryPinned 回调异常", it) }
                }
            }
        )
        ChipLog.i("已挂 HeadsUpManagerImpl.setEntryPinned")
        true
    }.getOrElse {
        ChipLog.e("挂 setEntryPinned 失败", it)
        false
    }

    /** chip 点击的 flow collector 入口：参数就是被点击的那条通知的 key */
    private fun hookChipEmit(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.collection.coordinator.HeadsUpCoordinator\$attach\$3\$1",
            classLoader
        )
        XposedBridge.hookAllMethods(
            clazz,
            "emit",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val key = param.args.getOrNull(0)?.toString() ?: "?"
                        ChipLog.mark("chip点击链路 emit key=$key")
                    }.onFailure { ChipLog.e("chip emit 回调异常", it) }
                }
            }
        )
        ChipLog.i("已挂 HeadsUpCoordinator\$attach\$3\$1.emit（chip 点击入口）")
        true
    }.getOrElse {
        ChipLog.e("挂 chip emit 失败（${it.message}）—— 类名可能与设备不符，属预期", it)
        false
    }

    // ------------------------------------------------------------------ 视图层

    /** 展开行为：HU 行展开/收起，抓 key 和展开状态 */
    private fun hookExpandableRow(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", classLoader
        )
        for (name in listOf("onExpansionChanged", "setUserExpanded")) {
            runCatching {
                XposedBridge.hookAllMethods(
                    clazz,
                    name,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            runCatching {
                                val key = runCatching {
                                    XposedHelpers.getObjectField(param.thisObject, "mKey").toString()
                                }.getOrDefault("?")
                                val expanded = param.args.getOrNull(0)?.toString() ?: "?"
                                ChipLog.i("ExpandableNotificationRow.$name key=$key expanded=$expanded")
                            }.onFailure { ChipLog.e("row $name 回调异常", it) }
                        }
                    }
                )
                ChipLog.i("已挂 ExpandableNotificationRow.$name")
            }.onFailure { ChipLog.e("挂 ExpandableNotificationRow.$name 失败", it) }
        }
        true
    }.getOrElse {
        ChipLog.e("挂 ExpandableNotificationRow 失败", it)
        false
    }

    // ------------------------------------------------------------------ 资格层

    /**
     * 确认通知到底有没有拿到 chip 资格（FLAG_PROMOTED_ONGOING）。
     * 落点：NotificationEntry 构造时 dump mSbn 的 flags，看 promoted 位。
     * 这条能一锤定音地回答「带自定义视图的通知为什么不 promoted」。
     */
    private fun hookPromotedFlag(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.collection.NotificationEntry", classLoader
        )
        XposedBridge.hookAllConstructors(
            clazz,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val sbn = runCatching {
                            XposedHelpers.getObjectField(param.thisObject, "mSbn")
                        }.getOrNull() ?: return@runCatching
                        val notif = runCatching {
                            XposedHelpers.callMethod(sbn, "getNotification")
                        }.getOrNull() ?: return@runCatching
                        val flags = runCatching {
                            XposedHelpers.getIntField(notif, "flags")
                        }.getOrDefault(0)
                        // FLAG_PROMOTED_ONGOING = 262144 (0x40000)，来自 android-37.0 android.jar javap -constants
                        val pkg = runCatching {
                            XposedHelpers.callMethod(sbn, "getPackageName").toString()
                        }.getOrDefault("?")
                        ChipLog.i("NotificationEntry 构造 pkg=$pkg flags=0x${Integer.toHexString(flags)} " +
                            "(promoted=${(flags and 0x00040000) != 0})")
                    }.onFailure { ChipLog.e("promoted flag 读取异常", it) }
                }
            }
        )
        ChipLog.i("已挂 NotificationEntry 构造（dump promoted 标志）")
        true
    }.getOrElse {
        ChipLog.e("挂 NotificationEntry 构造失败", it)
        false
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 方案 A 的核心落点侦察：三种内容视图的最终注入点。
     *
     * chip 点击弹出的那张卡，最终由 NotificationContentView 的
     * setHeadsUpChild / setContractedChild / setExpandedChild 之一
     * 把膨胀好的视图塞进去。
     * 反编译确认：HU 卡走 NewRemoteViews.headsUp → applyRemoteView → setHeadsUpChild；
     * expanded 走 setExpandedChild；contracted 走 setContractedChild。
     *
     * 这里只侦察：dump 参数 View 的类名、所属 key，
     * 只记录 child != null 的调用（child=null 是清空，纯噪音），
     * 用来确定「promoted 通知的 HU 卡到底走哪个 setter」。
     */
    private fun hookContentSetters(): Boolean = runCatching {
        val clazz = XposedHelpers.findClass(
            "com.android.systemui.statusbar.notification.row.NotificationContentView", classLoader
        )
        for (name in listOf("setHeadsUpChild", "setContractedChild", "setExpandedChild")) {
            runCatching {
                XposedBridge.hookAllMethods(
                    clazz,
                    name,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching {
                                val child = param.args.getOrNull(0) ?: return@runCatching
                                val key = readKey(param.thisObject)
                                val childCls = child.javaClass.name
                                val id = runCatching {
                                    val idInt = (child as? android.view.View)?.id ?: -1
                                    "0x" + Integer.toHexString(idInt)
                                }.getOrDefault("?")
                                ChipLog.mark(
                                    "$name key=$key child=$childCls id=$id"
                                )
                            }.onFailure { ChipLog.e("$name 侦察异常", it) }
                        }
                    }
                )
                ChipLog.i("已挂 NotificationContentView.$name")
            }.onFailure { ChipLog.e("挂 $name 失败", it) }
        }
        true
    }.getOrElse {
        ChipLog.e("挂 NotificationContentView setter 失败（${it.message}）", it)
        false
    }

    /** 从 NotificationContentView 沿 mContainingNotification -> row -> mKey 取通知 key */
    private fun readKey(contentView: Any): String {
        return runCatching {
            val row = XposedHelpers.getObjectField(contentView, "mContainingNotification")
            val key = XposedHelpers.getObjectField(row, "mKey") as? String
            key ?: "?"
        }.getOrDefault("?")
    }

    /** 把 PinnedStatus 对象 dump 成可读字符串（字段名可能因版本而异，尽力而为） */
    private fun describePinnedStatus(obj: Any?): String {
        if (obj == null) return "null"
        return runCatching {
            val sb = StringBuilder(obj.javaClass.simpleName).append("{")
            val names = listOf(
                "isHeadsUp", "pinned", "shouldHeadsUp", "isPinned", "mPinned"
            )
            val found = names.mapNotNull { n ->
                runCatching {
                    val f = obj.javaClass.getField(n)
                    "$n=${f.get(obj)}"
                }.getOrNull()
            }
            sb.append(found.joinToString(", "))
            sb.append("}")
            sb.toString()
        }.getOrDefault(obj.toString())
    }
}
