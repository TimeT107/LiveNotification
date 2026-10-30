package com.example.livenotification.navihook

import android.app.AndroidAppHelper
import android.content.Intent
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 高德进程内的转向指令抓取器（LSPosed 作用域需包含 com.autonavi.minimap）。
 *
 * ============ 为什么要在高德进程里 hook ============
 * 反编译结论（高德 17.00.0.2005）：导航通知**只有常驻模板文案**
 * （`notification_title_keep_navi`「高德地图持续为您导航」+
 * `notification_content_foot_navi`「正在为您步行导航>>」），
 * 而「91米后右转 / 进入立秋路」这类转向指令只存在于 App 界面与语音里 ——
 * 通知链路永远拿不到。所以要进到高德进程，从数据源头截。
 *
 * ============ 抓哪几个面（从外到内，多路兜底）============
 * ① AJX3 页面与原生之间的 JS 数据回调：
 *     `AjxModuleBridge.callJsFunction(name, json)` /
 *     `ModuleJsBridge.callJsDataCallback(name, json)`
 *    导航页（Ajx3Page 子类，步行/骑行/驾车都是）靠这条把导航数据推给 JS。
 * ② 老版 JS 适配器 `JsAdapter.callJs(url, json)`。
 * ③ WebView.loadUrl / evaluateJavascript：JS 里拼好的文案（含转向）。
 * ④ TextView.setText：横幅/native 控件上的成品文字（如「91米后 右转」）。
 * ⑤ Canvas.drawText：**自绘**横幅（不经过 TextView 的那种，只在画布上画字）。
 *    高德高帧率的导航 UI 有相当一部分是直接画在画布上的，这条是兜底关键。
 * ⑥ TextToSpeech.speak：语音播报原文（「前方91米右转，进入立秋路」），
 *    比界面文字更完整。
 *
 * 命中后只做一件轻量的事：把原始片段广播回本应用（带包名与来源类型），
 * 由应用侧统一解析、落样本、发 chip。**不在高德进程里做任何重活**：
 * 所有钩子都先做长度/关键词的廉价过滤，并做了 500ms 节流 + 去重，
 * 避免拖慢高德。
 */
class NaviBridgeHook(private val classLoader: ClassLoader) {

    companion object {
        private const val TAG = "LiveNaviHook"

        const val ACTION = "com.example.livenotification.NAVI_BRIDGE"

        /** 心跳类型：证明 hook 真的装进了高德进程（诊断页据此判断作用域是否生效） */
        const val KIND_HELLO = "__hello__"

        /** 视图树探针：把高德界面的 View/Label 文本整棵导出，用来判定横幅是 View 还是 native 绘制 */
        const val KIND_VIEWTREE = "__viewtree__"

        /** 轻量探针：直接给出当前屏幕上像导航横幅的文字（多条用 \u0001 分隔），可解析 */
        const val KIND_PROBE = "__probe__"

        /**
         * 回传令牌。
         *
         * 之前用 `sentFromUid` 校验来源，真机实测**全部被判为"非高德来源"而丢弃** ——
         * 钩子抓到的数据一条都没进来过（诊断页一直空、样本文件从没生成）。
         * 改成令牌校验：广播里带这个常量，接收端比对即可。
         * 强度不高但足够（非公开字符串，只影响导航卡片显示，不涉及任何敏感权限）。
         */
        const val SIG = "LN-NAVI-9F3A71"

        /** 视图树最多导出次数（抓不到导航页就一直每 20s 抓，上限兜底） */
        private const val VIEWTREE_MAX_DUMPS = 30

        private const val HOST = "com.example.livenotification"

        /** 转向/距离类关键词：命中任意一个才有必要看这条字符串 */
        private val TURN_WORDS = listOf(
            "米后", "右转", "左转", "掉头", "直行", "靠左", "靠右",
            "右前方", "左前方", "进入环岛", "驶入", "进入"
        )

        /** 可以单独出现的纯动作词（横幅把动作和路名拆成两个控件时） */
        private val ACTION_ONLY = setOf(
            "右转", "左转", "直行", "掉头", "靠左", "靠右",
            "左前方", "右前方", "左后方", "右后方",
            "进入环岛", "驶出环岛", "沿当前道路直行"
        )

        /** JSON 字段名（结构化导航数据），命中即认为是有价值的载荷 */        private val JSON_KEYS = listOf(
            "nextRoadName", "next_road_name", "remainDistance", "remain_distance",
            "nextRoad", "roadName", "turnIcon", "iconType", "guideInfo"
        )

        private var lastSendAt = 0L
        private var lastRaw = ""
        private var sendCount = 0

        /** 诊断用：前 N 条 AJX 文本样本的日志计数（证明钩子活着） */
        @Volatile
        private var ajxTextLogCount = 0

        /** 诊断用：前 N 条 AJX 属性赋值的日志计数 */
        @Volatile
        private var attrLogCount = 0

        /** 视图树已经 dump 过几次（导航中界面会变好几次，dump 前几次即可） */
        @Volatile
        private var viewTreeDumps = 0

        /** 上一次 dump 的内容指纹：界面没变就不重复回传，省广播也省样本文件 */
        @Volatile
        private var lastDumpHash = 0

        /** 上一次探针抓到的横幅候选串（变了才回传） */
        @Volatile
        private var lastBannerKey = ""

        /** 上一次探针回传的时刻（用于内容不变时的 8 秒心跳重发） */
        @Volatile
        private var lastBannerAt = 0L

        /** 探针累计命中次数（诊断用） */
        @Volatile
        private var probeHits = 0

        /** 探针扫过多少次（诊断用） */
        @Volatile
        private var probeRuns = 0

        /** 防重入（dump 里调 getText 可能又被自己的钩子拦到） */
        @Volatile
        private var dumping = false

        /** 最近一次高德 Activity 的 decorView（弱引用，避免泄漏） */
        @Volatile
        private var lastDecor: java.lang.ref.WeakReference<android.view.View>? = null

        /** Application 引用：hook 装得早时 [AndroidAppHelper.currentApplication] 可能还是 null */
        @Volatile
        private var appRef: android.app.Application? = null
    }

    fun install() {
        hookApplicationRef()
        hookJsBridges()
        hookAjxAll()
        hookWebView()
        hookTextView()
        hookAjxText()
        hookAjxAttributes()
        hookContentDescription()
        hookViewTree()
        hookFastProbe()
        hookCanvas()
        hookTts()
        // 心跳：告诉应用侧「钩子装上了，当前进程是 xxx」。
        // 诊断页没收到心跳 = LSPosed 作用域没勾高德，或勾了但高德没重启过。
        emitHello()
        XposedBridge.log("$TAG: 已装好（高德进程内的转向指令抓取）")
    }

    // ============================================================
    // ⓪ Application 引用
    // ============================================================

    private fun hookApplicationRef() {
        runCatching {
            val cls = XposedHelpers.findClass("android.app.Instrumentation", classLoader)
            XposedBridge.hookAllMethods(cls, "callApplicationOnCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.args?.firstOrNull() as? android.app.Application)?.let { appRef = it }
                }
            })
        }
    }

    // ============================================================
    // ① ② JS 桥
    // ============================================================

    private fun hookJsBridges() {
        // AJX3（高德导航页用的就是这套）
        hookAll("com.autonavi.minimap.ajx3.modules.internalmodules.AjxModuleBridge", "callJsFunction")
        hookAll("com.autonavi.minimap.ajx3.modules.ModuleJsBridge", "callJsDataCallback")
        // AJX3 引擎的事件下发（moduleId / eventName / data / pageId）
        hookAll("com.autonavi.minimap.ajx3.Ajx", "H")
        hookAll("com.autonavi.minimap.ajx3.Ajx", "G")
        hookAll("com.autonavi.minimap.ajx3.Ajx", "z")
        hookAll("com.autonavi.minimap.ajx3.Ajx", "d")
        // 老版 JS 适配器
        hookAll("com.amap.bundle.jsadapter.JsAdapter", "callJs")
        hookAll("com.amap.bundle.jsadapter.JsAdapter", "callJsOnUI")
    }

    private fun hookAll(className: String, method: String) {
        runCatching {
            val c = XposedHelpers.findClass(className, classLoader)
            XposedBridge.hookAllMethods(c, method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val args = param.args ?: return
                        for (a in args) {
                            // 只看字符串/JSON 对象，避免对大对象做 toString 拖性能
                            val s = when {
                                a is String -> a
                                a is CharSequence -> a.toString()
                                a != null && a.javaClass.name.contains("JSON") -> a.toString()
                                else -> null
                            } ?: continue
                            if (interesting(s)) {
                                emit(kind = "$className.$method", raw = s)
                                return
                            }
                        }
                    }
                }
            })
            XposedBridge.log("$TAG: hook $className.$method ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook $className.$method 失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ③ WebView
    // ============================================================

    private fun hookWebView() {
        runCatching {
            val cls = XposedHelpers.findClass("android.webkit.WebView", classLoader)
            XposedBridge.hookAllMethods(cls, "loadUrl", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val s = param.args?.firstOrNull() as? String ?: return
                    if (interesting(s)) emit("WebView.loadUrl", s)
                }
            })
            XposedBridge.hookAllMethods(cls, "evaluateJavascript", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val s = param.args?.firstOrNull() as? String ?: return
                    if (interesting(s)) emit("WebView.evaluateJavascript", s)
                }
            })
            XposedBridge.log("$TAG: hook WebView ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook WebView 失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ④ TextView（横幅成品文字）
    // ============================================================

    private fun hookTextView() {
        runCatching {
            val cls = XposedHelpers.findClass("android.widget.TextView", classLoader)
            XposedBridge.hookAllMethods(cls, "setText", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cs = param.args?.firstOrNull() as? CharSequence ?: return
                    // 横幅文字很短；长文本先按长度筛掉，避免遍历大字符串
                    if (cs.length !in 2..40) return
                    val s = cs.toString()
                    if (looksLikeBanner(s)) emit("TextView.setText", s)
                }
            })
            XposedBridge.log("$TAG: hook TextView ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook TextView 失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ④b AJX3 自定义文本控件（真机定位：横幅不是 android.widget.TextView）
    // ============================================================

    /**
     * 真机日志实锤：11:57 所有钩子都装好了、导航全程 **0 命中** ——
     * 说明横幅文字既不走 `android.widget.TextView`，也不走 JS 桥/WebView。
     *
     * 原因：高德界面是 AJX3 自绘体系，文本控件是
     * `com.autonavi.minimap.ajx3.widget.view.Label`（extends View，
     * 在 `mProperty.beforeDraw()` 里自己拿 Canvas 画字），
     * 真正的文本入口是 `Label.setText(String)`。
     * 这里把 AJX 的几个文本型控件全部挂上，任一命中即可。
     */
    private fun hookAjxText() {
        val classes = listOf(
            "com.autonavi.minimap.ajx3.widget.view.Label",
            "com.autonavi.minimap.ajx3.widget.view.TextArea",
            "com.autonavi.minimap.ajx3.widget.view.Html",
            "com.autonavi.minimap.ajx3.views.OfflineLabel",
            "com.autonavi.minimap.ajx3.widget.gradient.LinearGradientLabel"
        )
        for (cn in classes) {
            runCatching {
                val c = XposedHelpers.findClass(cn, classLoader)
                XposedBridge.hookAllMethods(c, "setText", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cs = param.args?.firstOrNull() as? CharSequence ?: return
                        if (cs.length !in 2..40) return
                        val s = cs.toString()
                        if (looksLikeBanner(s)) {
                            emit("${cn.substringAfterLast('.')}.setText", s)
                        } else if (ajxTextLogCount < 20 && s.length in 2..20) {
                            // 前 20 条任意 AJX 文本都记一行：用来区分
                            // 「钩子没生效」和「钩子生效了但横幅文案不是这个控件」。
                            ajxTextLogCount++
                            XposedBridge.log("$TAG: AJX文本样本[$ajxTextLogCount] $s")
                        }
                    }
                })
                XposedBridge.log("$TAG: hook $cn.setText ok")
            }.onFailure {
                XposedBridge.log("$TAG: hook $cn.setText 失败 ${it.javaClass.simpleName}")
            }
        }
    }

    // ============================================================
    // ④c AJX 属性通道 + 无障碍事件（真机定位后的新怀疑点）
    // ============================================================

    /**
     * 真机实锤：`Label.setText` 在**首页**能命中（抓到「公交地铁」「打车」…），
     * 但**导航全程 0 命中** —— 钩子活着，是导航页不走 setText。
     *
     * AJX3 更新控件内容的主通道其实是
     * `setAttribute(String name, Object value, boolean, boolean, boolean, boolean)`，
     * 文本走 `name = "text"`。把这条挂上。
     *
     * 同时挂 `onPopulateAccessibilityEvent`：`Label` 自己实现了它
     * （smali 里明确往 AccessibilityNodeInfo 里写 text），
     * 无障碍事件带的就是屏幕上**成品文字**，比任何数据层都直接。
     */
    private fun hookAjxAttributes() {
        val classes = listOf(
            "com.autonavi.minimap.ajx3.widget.view.Label",
            "com.autonavi.minimap.ajx3.widget.view.TextArea",
            "com.autonavi.minimap.ajx3.widget.view.Html",
            "com.autonavi.minimap.ajx3.views.OfflineLabel",
            "com.autonavi.minimap.ajx3.widget.gradient.LinearGradientLabel"
        )
        for (cn in classes) {
            runCatching {
                val c = XposedHelpers.findClass(cn, classLoader)
                XposedBridge.hookAllMethods(c, "setAttribute", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            val name = param.args?.getOrNull(0) as? String ?: return
                            val n = name.lowercase()
                            if (n != "text" && n != "html" && n != "value" && n != "title") return
                            val s = param.args.getOrNull(1)?.toString() ?: return
                            if (s.length !in 1..80) return
                            if (looksLikeBanner(s)) {
                                emit("${cn.substringAfterLast('.')}.setAttribute($n)", s)
                            } else if (attrLogCount < 40) {
                                attrLogCount++
                                XposedBridge.log("$TAG: 属性样本[$attrLogCount] $n=$s")
                            }
                        }
                    }
                })
                XposedBridge.hookAllMethods(
                    c, "onPopulateAccessibilityEvent", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching {
                                // 不直接引用 AccessibilityEvent 类：反射取 text，
                                // 避免模块类在宿主里解析 AccessibilityEvent 失败
                                val ev = param.args?.getOrNull(0) ?: return
                                val list = XposedHelpers.callMethod(ev, "getText") as? List<*>
                                    ?: return
                                val sb = StringBuilder()
                                for (o in list) {
                                    if (sb.isNotEmpty()) sb.append('|')
                                    sb.append(o?.toString().orEmpty())
                                }
                                val t = sb.toString()
                                if (t.length in 2..200 && interesting(t)) {
                                    emit("${cn.substringAfterLast('.')}.a11y", t)
                                }
                            }
                        }
                    })
                XposedBridge.log("$TAG: hook $cn setAttribute/a11y ok")
            }.onFailure {
                XposedBridge.log("$TAG: hook $cn setAttribute 失败 ${it.javaClass.simpleName}")
            }
        }
    }

    // ============================================================
    // ④d AJX 引擎全量静态方法（找出真正的数据下发通道）
    // ============================================================

    /**
     * 之前只猜了 `Ajx.H/G/z/d` 四个方法名。导航数据到底走哪个方法没人知道，
     * 所以这里把 `Ajx` 里**所有**「带 String 参数的静态方法」全部挂上，
     * 命中才回传（用同一套关键词过滤），一次把真实通道找出来。
     */
    private fun hookAjxAll() {
        runCatching {
            val c = XposedHelpers.findClass("com.autonavi.minimap.ajx3.Ajx", classLoader)
            var n = 0
            for (m in c.declaredMethods) {
                if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                if (m.parameterTypes.isEmpty()) continue
                val hasStr = m.parameterTypes.any {
                    it == String::class.java ||
                        CharSequence::class.java.isAssignableFrom(it)
                }
                if (!hasStr) continue
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            for (a in param.args ?: return) {
                                val s = a as? String ?: continue
                                if (s.length in 2..8000 && interesting(s)) {
                                    emit("Ajx.${param.method.name}", s)
                                    return
                                }
                            }
                        }
                    }
                })
                n++
            }
            XposedBridge.log("$TAG: Ajx 全量钩子已装 $n 个")
        }.onFailure {
            XposedBridge.log("$TAG: Ajx 全量钩子失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ④d-2 contentDescription（真机定位后的关键通道）
    // ============================================================

    /**
     * 真机样本实锤（12:46 路线详情页）：
     *
     *     Html ▸ ⓓ50米后左转  进入  立冬路
     *     Html ▸ ⓓ50米后右转  进入  红河中路
     *
     * 前面的 `ⓓ` 表示这些字**不在 text 里，而在 contentDescription 里**。
     * 高德的 AJX Html/Label 控件是自绘的（`beforeDraw` 里自己拿 Canvas 画字），
     * `getText()` 常常是空的；为了让无障碍读屏器能念出来，高德把成品文字
     * 塞进了 contentDescription —— 而导航横幅「91米后右转 / 进入立秋路」
     * 跟这些行是同一套控件、同一种写法。
     *
     * 所以这是最直的一条实时通道：横幅每次刷新距离都会重新
     * `setContentDescription(...)`，我们直接截下来。
     *
     * 过滤必须廉价：contentDescription 在整个 App 里调用极频繁
     * （每个列表项、每个木块标签都会设），所以先做长度 + 单字符 indexOf 预筛。
     */
    private fun hookContentDescription() {
        runCatching {
            val cls = XposedHelpers.findClass("android.view.View", classLoader)
            XposedBridge.hookAllMethods(cls, "setContentDescription", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val cs = param.args?.getOrNull(0) as? CharSequence ?: return
                        val n = cs.length
                        // 横幅短句；超长的多半是整块卡片描述，解析价值低且占带宽
                        if (n < 3 || n > 120) return
                        // 最廉价的一道闸：连「米」和「进入」都没有，直接放行
                        if (cs.indexOf('米') < 0 && cs.indexOf('进') < 0) return
                        val s = cs.toString()
                        if (looksLikeBanner(s)) emit("View.desc", s)
                    }
                }
            })
            XposedBridge.log("$TAG: hook View.setContentDescription ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook View.setContentDescription 失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ④d-3 轻量探针（不依赖任何 hook 点的兜底，1.5s 一次）
    // ============================================================

    /**
     * 为什么还要这个：contentDescription 钩子只覆盖「用 setContentDescription
     * 更新文字」的情况；高德也可能一次性把整棵 AJX 视图树贴上来、或者
     * 只在首次设置后就不再调用。视图树 dump 太慢（20s 一次），跟不上
     * 导航横幅每秒刷新的距离。
     *
     * 这里做一个只读的轻量扫描：每 1.5 秒遍历一次当前窗口的 View 树，
     * 只挑「短 + 含米/进入 + 命中横幅句式」的 text/contentDescription，
     * 拼成一串去重后回传。节点上限 600、深度 40，找不到就只花几毫秒。
     *
     * 预览页保护：如果这次扫描在树里看到了「路线详情 / 方案1 / 开始导航」，
     * 说明用户只是在看路线预览（不是导航中），本次候选全部丢弃 ——
     * 否则点一下「路线」就会弹出导航卡片。
     */
    private fun hookFastProbe() {
        runCatching {
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            h.postDelayed(object : Runnable {
                override fun run() {
                    runCatching { probeOnce() }
                    h.postDelayed(this, 1500)
                }
            }, 3000)
            XposedBridge.log("$TAG: 轻量探针已启动（3s 首扫，之后每 1.5s）")
        }.onFailure {
            XposedBridge.log("$TAG: 轻量探针失败 ${it.javaClass.simpleName}")
        }
    }

    private fun probeOnce() {
        val d = lastDecor?.get() ?: return
        if (dumping) return
        probeRuns++
        val sb = StringBuilder()
        dumping = true
        var preview = false
        try {
            probeScan(d, sb, 0)
            preview = probePreviewFlag
        } catch (t: Throwable) {
            // 扫描失败不影响主流程
        } finally {
            dumping = false
            probePreviewFlag = false
        }
        // 候选条数：\u0001 分隔
        val candCount = if (sb.isEmpty()) 0 else sb.count { it == '\u0001' } + 1
        // 预览页保护只在「候选很多」时生效：导航中即使界面上残留了
        // 「开始导航/路线详情」字样，横幅候选也只会有一两条；
        // 路线预览页则是一整列「50米后右转 进入 XX路」，动辄十几条。
        // 早先只按字样判断，把正在导航的页面也误杀了（真机日志：
        // 探针#2/#3 判定为路线预览页，跳过）。
        if (preview && candCount >= 3) {
            if (probeRuns <= 10) {
                XposedBridge.log("$TAG: 探针#$probeRuns 判定为路线预览页（$candCount 条），跳过")
            }
            return
        }
        if (sb.isEmpty()) {
            if (probeRuns <= 10) XposedBridge.log("$TAG: 探针#$probeRuns 无横幅候选")
            return
        }
        val key = sb.toString()
        val now = SystemClock.elapsedRealtime()
        // 内容没变就不发 —— 但必须留一个"心跳重发"：
        // 应用侧进程被重启/卡片被系统清掉时，如果只在变化时才发，
        // 用户站着不动（距离不变）卡片就永远回不来了。
        if (key == lastBannerKey && now - lastBannerAt < 8000) return
        lastBannerKey = key
        lastBannerAt = now
        probeHits++
        XposedBridge.log("$TAG: 探针命中#$probeHits ${key.take(120)}")
        send(KIND_PROBE, key, throttle = false)
    }

    /** 扫描时顺带判断是不是路线预览页（用到就置位，probeOnce 里消费） */
    @Volatile
    private var probePreviewFlag = false

    private fun probeScan(v: android.view.View, sb: StringBuilder, depth: Int) {
        if (depth > 40 || sb.length > 600) return
        // 高德是「单 Activity + AJX 多页面」：页面切换后旧页面并不销毁，
        // 整棵 View 树里同时挂着路线详情页（一大串「50米后右转 进入 XX路」）
        // 和当前导航页。不过滤可见性的话：
        //   · 「路线详情」永远在树里 → 预览页保护会把导航数据全丢掉；
        //   · 候选串被缓存页面的路线列表占满，真正的横幅反而挤不进去。
        if (!v.isShown || v.width <= 0 || v.height <= 0) return
        val simple = v.javaClass.simpleName
        var t: String? = null
        if (v is android.widget.TextView) {
            t = runCatching { v.text?.toString() }.getOrNull()
        } else if (simple.contains("Label") || simple.contains("Text") || simple.contains("Html")) {
            t = runCatching {
                XposedHelpers.callMethod(v, "getText") as? CharSequence
            }.getOrNull()?.toString()
        }
        val desc = runCatching { v.contentDescription?.toString() }.getOrNull()
        // 预览页特征
        if ((t != null && (t.contains("路线详情") || t.contains("开始导航"))) ||
            (desc != null && (desc.contains("路线详情") || desc.contains("开始导航")))
        ) {
            probePreviewFlag = true
        }
        if (!desc.isNullOrBlank() && desc.length in 3..120 && looksLikeBanner(desc)) {
            appendBanner(sb, desc)
        }
        if (!t.isNullOrBlank() && t.length in 3..60 && looksLikeBanner(t)) {
            appendBanner(sb, t)
        }
        if (v is android.view.ViewGroup) {
            val n = v.childCount
            var i = 0
            while (i < n) {
                if (sb.length > 600) return
                probeScan(v.getChildAt(i), sb, depth + 1)
                i++
            }
        }
    }

    private fun appendBanner(sb: StringBuilder, s: String) {
        val flat = s.replace('\n', ' ').trim()
        if (flat.isEmpty()) return
        if (sb.contains(flat)) return
        if (sb.isNotEmpty()) sb.append('\u0001')
        sb.append(flat)
    }

    // ============================================================
    // ④e 视图树探针（判定横幅到底是 View 还是 native 绘制）
    // ============================================================

    /**
     * 这是本轮最关键的一次性体检：
     * 导航页 onResume 后延迟 5 秒，把整棵 View 树的「类名 + 文本」导出。
     *
     *  - 如果树里出现「沿 立冬路」「直行 118 米」→ 横幅是 View，
     *    直接按类名精确定位，问题立刻解决；
     *  - 如果树里**完全没有**这些字（只有地图 SurfaceView）→ 说明横幅是
     *    native 引擎渲染，Java 层永远读不到文字，只能换别的思路
     *    （无障碍读屏 / 屏幕识别）。
     *
     * 只 dump 前几次，且每次最多 320 个节点，不会拖慢高德。
     */
    private fun hookViewTree() {
        runCatching {
            // 不能用 Activity.onResume 拿 decorView：高德（以及很多大厂 App）
            // 的 Activity 里并不调用 super.onResume()，钩子根本不会触发
            // （真机实测：探针启动了但 lastDecor 一直是 null）。
            // ViewRootImpl.setView(decorView, ...) 是每个窗口建窗必经之路。
            val vrCls = XposedHelpers.findClass("android.view.ViewRootImpl", classLoader)
            XposedBridge.hookAllMethods(vrCls, "setView", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val v = param.args?.getOrNull(0) as? android.view.View ?: return
                        lastDecor = java.lang.ref.WeakReference(v)
                        XposedBridge.log(
                            "$TAG: 捕获窗口根 ${v.javaClass.simpleName}（视图树探针待命）"
                        )
                    }
                }
            })
            // 不能只在建窗时抓：用户点「开始导航」不会重建窗口。
            // 改成定时抓，抓到含导航词的界面就停。
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            h.postDelayed(object : Runnable {
                override fun run() {
                    runCatching {
                        val d = lastDecor?.get()
                        if (d != null) dumpTree(d)
                    }
                    if (viewTreeDumps < VIEWTREE_MAX_DUMPS) h.postDelayed(this, 20000)
                }
            }, 8000)
            XposedBridge.log("$TAG: 视图树探针已启动（8s 首抓，之后每 20s，最多 $VIEWTREE_MAX_DUMPS 次）")
        }.onFailure {
            XposedBridge.log("$TAG: 视图树探针失败 ${android.util.Log.getStackTraceString(it)}")
        }
    }

    private fun dumpTree(decor: android.view.View) {
        try {
            if (viewTreeDumps >= VIEWTREE_MAX_DUMPS) return
            if (dumping) return
            viewTreeDumps++
            val out = ArrayList<String>(320)
            val struct = ArrayList<String>(200)
            dumping = true
            try {
                collectTree(decor, out, struct, 0)
            } finally {
                dumping = false
            }
            var hasNav = false
            for (s in out) {
                if (s.contains('米') || s.contains("直行") || s.contains("右转") || s.contains("进入")) {
                    hasNav = true
                    break
                }
            }
            // 界面内容没变就不重复回传（之前是"抓到含导航词就彻底停"，
            // 结果在路线预览页就停了，真正进入导航反而一次都没抓到）。
            var h = 17
            for (s in out) h = h * 31 + s.hashCode()
            if (h == lastDumpHash && viewTreeDumps > 1) {
                XposedBridge.log("$TAG: 视图树内容未变（第 $viewTreeDumps 次），跳过回传")
                return
            }
            lastDumpHash = h
            send(
                KIND_VIEWTREE,
                "#$viewTreeDumps ${decor.javaClass.simpleName} 文字=${out.size} 结构=${struct.size} 含导航词=$hasNav",
                throttle = false
            )
            var i = 0
            while (i < out.size) {
                val end = minOf(i + 20, out.size)
                val sb = StringBuilder()
                var k = i
                while (k < end) {
                    if (k > i) sb.append('\n')
                    sb.append(out[k])
                    k++
                }
                send(KIND_VIEWTREE, sb.toString(), throttle = false)
                i = end
            }
            i = 0
            while (i < struct.size) {
                val end = minOf(i + 30, struct.size)
                val sb = StringBuilder()
                var k = i
                while (k < end) {
                    if (k > i) sb.append('\n')
                    sb.append(struct[k])
                    k++
                }
                send(KIND_VIEWTREE, sb.toString(), throttle = false)
                i = end
            }
            XposedBridge.log(
                "$TAG: 视图树导出 文字=${out.size} 结构=${struct.size} 含导航词=$hasNav（第 $viewTreeDumps 次）"
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: 视图树导出失败 ${android.util.Log.getStackTraceString(t)}")
        }
    }

    private fun collectTree(
        v: android.view.View,
        out: MutableList<String>,
        struct: MutableList<String>,
        depth: Int
    ) {
        if (depth > 36) return
        // 同 probeScan：跳过不可见的缓存页面，只导出「当前屏幕上真正存在的东西」
        if (!v.isShown || v.width <= 0 || v.height <= 0) return
        val simple = v.javaClass.simpleName
        if (depth <= 8 && struct.size < 200) {
            val pad = "  ".repeat(depth)
            struct.add("$pad$simple")
        }
        if (out.size < 320) {
            val text: String? = if (v is android.widget.TextView) {
                v.text?.toString()
            } else if (simple.contains("Label") || simple.contains("Text") ||
                simple.contains("Html")
            ) {
                runCatching {
                    XposedHelpers.callMethod(v, "getText") as? CharSequence
                }.getOrNull()?.toString()
            } else null
            val desc = v.contentDescription?.toString()
            if (!text.isNullOrBlank() || !desc.isNullOrBlank()) {
                var line = "$simple ▸ " + (text?.replace('\n', ' ')?.let { take(it, 48) } ?: "")
                if (!desc.isNullOrBlank()) line += " ⓓ" + take(desc, 24)
                out.add(line)
            }
        }
        if (v is android.view.ViewGroup) {
            val n = v.childCount
            var i = 0
            while (i < n) {
                collectTree(v.getChildAt(i), out, struct, depth + 1)
                i++
            }
        }
    }

    private fun take(s: String, n: Int): String = if (s.length <= n) s else s.substring(0, n)

    // ============================================================
    // ⑤ Canvas.drawText（自绘横幅兜底）
    // ============================================================

    /**
     * 高德把一部分导航 UI 直接画在 Canvas 上（不建 TextView），
     * 这种情况只有拦 `Canvas.drawText` 才拿得到字。
     *
     * 代价控制：drawText 在滚动/地图渲染时调用极多，所以过滤必须**极廉价** ——
     * 先判长度（2..40），再判有没有「米」字（String.indexOf(char) 是向量化的），
     * 只有这一步过了才进正则。绝不在这里做任何对象分配或日志。
     */
    private fun hookCanvas() {
        runCatching {
            val cls = XposedHelpers.findClass("android.graphics.Canvas", classLoader)
            XposedBridge.hookAllMethods(cls, "drawText", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val args = param.args ?: return
                        val s = when (val a0 = args.firstOrNull()) {
                            is String -> a0
                            is CharSequence -> a0.toString()
                            is CharArray -> {
                                // drawText(char[], index, count, ...)
                                val idx = (args.getOrNull(1) as? Int) ?: 0
                                val cnt = (args.getOrNull(2) as? Int) ?: 0
                                if (cnt in 2..40 && idx >= 0 && idx + cnt <= a0.size) {
                                    String(a0, idx, cnt)
                                } else null
                            }
                            else -> null
                        } ?: return
                        if (s.length !in 2..40) return
                        // 最快的一道闸：没有「米」字的绝大多数（地图地名/POI）直接走
                        if (!s.contains('米')) return
                        if (looksLikeBanner(s)) emit("Canvas.drawText", s)
                    }
                }
            })
            // Layout / StaticLayout 系的文本最终走的是 drawTextRun（**不是** drawText），
            // AJX 的 Label 只要用 Layout 排版就是这条路，所以两条都要挂。
            XposedBridge.hookAllMethods(cls, "drawTextRun", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val args = param.args ?: return
                        val s = when (val a0 = args.firstOrNull()) {
                            is String -> {
                                val st = (args.getOrNull(1) as? Int) ?: 0
                                val en = (args.getOrNull(2) as? Int) ?: a0.length
                                if (st in 0..en && en <= a0.length) a0.substring(st, en) else a0
                            }
                            is CharSequence -> a0.toString()
                            is CharArray -> {
                                val idx = (args.getOrNull(1) as? Int) ?: 0
                                val cnt = (args.getOrNull(2) as? Int) ?: 0
                                if (cnt in 2..40 && idx >= 0 && idx + cnt <= a0.size) {
                                    String(a0, idx, cnt)
                                } else null
                            }
                            else -> null
                        } ?: return
                        if (s.length !in 2..40) return
                        if (!s.contains('米')) return
                        if (looksLikeBanner(s)) emit("Canvas.drawTextRun", s)
                    }
                }
            })
            XposedBridge.log("$TAG: hook Canvas.drawText ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook Canvas.drawText 失败 ${it.javaClass.simpleName}")
        }
    }

    // ============================================================
    // ⑥ TTS 语音播报
    // ============================================================

    /**
     * 「前方91米右转，进入立秋路」这类播报文本比界面文字更完整。
     * 高德自带语音包时走自己的合成器（这条会空），但用系统 TTS 的场景能直接命中。
     */
    private fun hookTts() {
        runCatching {
            val cls = XposedHelpers.findClass("android.speech.tts.TextToSpeech", classLoader)
            XposedBridge.hookAllMethods(cls, "speak", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val s = param.args?.firstOrNull() as? CharSequence ?: return
                    if (s.length !in 2..200) return
                    val str = s.toString()
                    if (interesting(str)) emit("TTS.speak", str)
                }
            })
            XposedBridge.log("$TAG: hook TTS ok")
        }.onFailure {
            XposedBridge.log("$TAG: hook TTS 失败 ${it.javaClass.simpleName}")
        }
    }

    /** 「91米后 右转」「进入 立秋路」「300米左前方」这类横幅短句 */
    private fun looksLikeBanner(s: String): Boolean {
        val hasDist = s.contains("米") || s.contains("公里")
        if (hasDist && TURN_WORDS.any { s.contains(it) }) return true
        // 「进入 立秋路」单独出现也算（横幅第二行）
        if (s.startsWith("进入") && s.length <= 16) return true
        // 单独的动作词（横幅把「右转」和「进入立秋路」拆成两个控件时，
        // 动作那一半没有距离、也不以「进入」开头，这里要单独放行，
        // 否则转向动作会丢、只剩路名）
        val t = s.trim()
        if (t.length <= 6 && ACTION_ONLY.contains(t)) return true
        return false
    }

    // ============================================================
    // 过滤 / 节流 / 回传
    // ============================================================

    private fun interesting(s: String): Boolean {
        if (s.isEmpty() || s.length > 8000) return false
        if (TURN_WORDS.any { s.contains(it) }) return true
        if (JSON_KEYS.any { s.contains(it) }) return true
        return false
    }

    private fun currentApp(): android.content.Context? =
        appRef ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()

    private fun processName(): String = runCatching {
        Class.forName("android.app.ActivityThread", false, classLoader)
            .getMethod("currentProcessName")
            .invoke(null) as? String
    }.getOrNull() ?: "unknown"

    private fun emitHello() {
        val name = processName()
        send(kind = KIND_HELLO, raw = name, throttle = false)
        XposedBridge.log("$TAG: 心跳已发 process=$name")
    }

    private fun emit(kind: String, raw: String) = send(kind, raw, throttle = true)

    private fun send(kind: String, raw: String, throttle: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (throttle) {
            // 内容没变就不重复发（3 秒内同一句只发一次）。
            // 节流窗口只留 120ms：横幅是「91米后右转」和「进入立秋路」
            // 两个 Label 前后脚设进来的，间隔常常 <300ms，
            // 窗口设大了会把后半句（路名）丢掉。
            if (raw == lastRaw && now - lastSendAt < 3000) return
            if (now - lastSendAt < 120) return
            lastSendAt = now
            lastRaw = raw
            sendCount++
        }

        runCatching {
            val ctx = currentApp() ?: return
            val i = Intent(ACTION)
                .setPackage(HOST)
                .putExtra("sig", SIG)
                .putExtra("pkg", "com.autonavi.minimap")
                .putExtra("kind", kind)
                .putExtra("raw", raw.take(2000))
            ctx.sendBroadcast(i)
        }.onFailure {
            XposedBridge.log("$TAG: 广播失败 ${it.javaClass.simpleName}")
        }

        if (throttle && sendCount <= 20) {
            XposedBridge.log("$TAG: 命中[$kind] ${raw.take(160)}")
        }
    }
}
