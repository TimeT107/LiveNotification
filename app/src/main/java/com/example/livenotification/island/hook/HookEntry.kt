package com.example.livenotification.island.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 模块入口（见 assets/xposed_init）。
 *
 * 作用域只有一个：com.android.systemui
 * 只做一件事：把 [SystemUiHook] 装上去；所有异常都在内部吞掉并记日志，
 * 保证绝不会把 SystemUI 搞崩。
 */
class HookEntry : IXposedHookLoadPackage, IXposedHookZygoteInit {

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam?) {
        XposedBridge.log("锁屏岛: zygote 初始化，modulePath=${startupParam?.modulePath}")
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam?) {
        val pkg = lpparam?.packageName ?: return

        // ===== 高德进程：转向指令抓取（通知里没有转向信息，只能进进程截）=====
        // LSPosed 作用域需要把「高德地图」也勾上，否则这里不会被执行。
        if (pkg == "com.autonavi.minimap") {
            try {
                com.example.livenotification.navihook.NaviBridgeHook(
                    lpparam.classLoader
                ).install()
            } catch (t: Throwable) {
                XposedBridge.log("高德转向抓取: 安装 hook 失败 -> $t")
            }
            return
        }

        if (pkg != "com.android.systemui") return

        XposedBridge.log("锁屏岛: 命中 SystemUI，processName=${lpparam.processName}")

        try {
            SystemUiHook(lpparam.classLoader, lpparam.processName).install()
        } catch (t: Throwable) {
            XposedBridge.log("锁屏岛: 安装 hook 失败 -> $t")
            XposedBridge.log(t)
        }

        // ===== 锁屏小组件（独立子包 lockwidgets，与锁屏岛互不依赖）=====
        // 单独 try/catch：小组件出任何问题都不允许影响锁屏岛。
        try {
            com.example.livenotification.lockwidgets.LockWidgetsHook(
                lpparam.classLoader,
                lpparam.processName
            ).install()
        } catch (t: Throwable) {
            XposedBridge.log("锁屏小组件: 安装 hook 失败 -> $t")
            XposedBridge.log(t)
        }

        // ===== chip 实验性定位 hook（独立子包 chip，纯侦察不改行为）=====
        // 单独 try/catch：定位 hook 打不到类名/方法名是预期，绝不影响上面两个模块。
        try {
            com.example.livenotification.chip.ChipHook(
                lpparam.classLoader,
                lpparam.processName
            ).install()
        } catch (t: Throwable) {
            XposedBridge.log("chip 定位: 安装 hook 失败 -> $t")
            XposedBridge.log(t)
        }

        // ===== chip 替换 hook（方案 A 实装：把 promoted 通知的内容卡换成自绘卡）=====
        // 单独 try/catch：替换逻辑出问题不允许影响定位 hook 和上面所有模块。
        try {
            com.example.livenotification.chip.ChipReplaceHook(
                lpparam.classLoader,
                lpparam.processName
            ).install()
        } catch (t: Throwable) {
            XposedBridge.log("chip 替换: 安装 hook 失败 -> $t")
            XposedBridge.log(t)
        }
    }
}
