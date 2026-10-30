package com.example.livenotification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.livenotification.island.config.ConfigPush
import com.example.livenotification.island.config.ConfigStore
import com.example.livenotification.island.config.IslandConfig

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // 只在收到开机完成广播时触发
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // 启动前台服务，让通知继续在后台运行
            val serviceIntent = Intent(context, LiveService::class.java)
            context.startForegroundService(serviceIntent)

            // ★ 通知监听器自检：已授权但没连上 → 主动 requestRebind
            // （否则开机后音乐 chip / 导航实时通知会静默失联）
            ListenerHealth.ensureRebindIfEnabled(context)

            // ============ 不再"开机强制打开"（2026-10-30 用户反馈）============
            //
            // 旧逻辑每次开机都把「锁屏岛」「锁屏小组件」强写为开，理由是
            // "安装后和重启后默认打开"。实际观感是：用户关掉之后，重启又自己开了，
            // 用户原话"为什么我每次重启之后又自动给我把这俩打开了"。
            //
            // 现在的规则：
            //   · 默认值改为关（见 IslandConfig.DEF_ENABLED / WidgetPrefs）；
            //   · 用户主动关掉的，**永不自作主张改回来**；
            //   · 只有「熔断自救」写下的关闭才复位 —— 那不是用户的意愿，
            //     而是一次布局事故的副产物，不复位会让模块永久失联。
            runCatching {
                val breakerOff = ConfigStore.getBoolean(
                    context, IslandConfig.KEY_BREAKER_OFF, false
                )
                if (breakerOff) {
                    ConfigStore.putBoolean(context, IslandConfig.KEY_ENABLED, true)
                    ConfigStore.putBoolean(context, IslandConfig.KEY_BREAKER_OFF, false)
                    ConfigPush.notifySystemUi(context)
                }
            }
            // 锁屏小组件没有熔断机制，所以**一行都不写** —— 完全尊重设置。
        }
    }
}
