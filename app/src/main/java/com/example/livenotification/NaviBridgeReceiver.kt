package com.example.livenotification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.livenotification.navihook.NaviBridgeHook

/**
 * 接收高德进程内 hook 回传的导航原始片段。
 *
 * 安全：高德进程与本应用是不同 UID，只能走 exported 广播；
 * SDK 34+ 用 [sentFromUid] 校验发送方确实是高德，避免任意应用伪造实时通知。
 *
 * 除了发 chip，这里还负责把证据留给「导航抓取诊断」页：
 * `kind = "__hello__"` 是 hook 装载心跳（证明作用域真的生效了），
 * 其余都是命中片段 + 解析结果。
 */
class NaviBridgeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NaviBridgeHook.ACTION) return

        // 来源校验：用回传令牌（不用 sentFromUid —— 真机实测它把高德自己发的
        // 广播也判成"非高德来源"，导致整条链路静默丢弃）。
        val sig = intent.getStringExtra("sig")
        if (sig != NaviBridgeHook.SIG) {
            Log.w("NaviBridge", "丢弃令牌不符的广播 sig=$sig")
            return
        }

        val pkg = intent.getStringExtra("pkg") ?: "com.autonavi.minimap"
        val raw = intent.getStringExtra("raw") ?: return
        val kind = intent.getStringExtra("kind").orEmpty()

        // ① hook 装载心跳：不带转向内容，只用于诊断页判断"钩子到底装上没有"
        if (kind == NaviBridgeHook.KIND_HELLO) {
            NaviProbe.recordHello(raw)
            return
        }

        // ② 命中片段：无论解析成功与否都落样本（诊断价值就在"解析失败的那条"）
        //    视图树例外：一次 dump 就是几百行，而样本文件只有 200 行上限，
        //    每 20 秒一次 dump 会把真正的命中记录整份冲掉（实测：导航中
        //    navi_raw.log 里只剩界面结构，"直行78米"这类关键行全没了）。
        if (kind == NaviBridgeHook.KIND_VIEWTREE) {
            NaviProbe.recordSample(kind, raw, "视图树（体积大，不落盘）")
            return
        }
        NaviRawSamples.record(context, kind, raw)

        // ③ 探针数据（视图树等以 "__" 开头的内部类型）：只留证据，不当导航数据解析。
        //    例外是轻量探针 —— 它给的就是屏幕上像横幅的成品文字，直接进解析链路。
        if (kind.startsWith("__") && kind != NaviBridgeHook.KIND_PROBE) {
            NaviProbe.recordSample(kind, raw, "探针数据（不解析）")
            return
        }

        val parsed = runCatching {
            NavigationNotificationHandler.publishFromBridge(context, pkg, raw)
        }.getOrElse { "解析异常:${it.javaClass.simpleName}" }
        NaviProbe.recordSample(kind, raw, parsed)
    }
}
