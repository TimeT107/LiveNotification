package com.example.livenotification

import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * 通知监听器健康自检。
 *
 * 真机已知问题：装新 APK / SystemUI 重启后，系统把 NotificationListenerService
 * 断开且不自动重绑 → 音乐 chip 和导航/外卖实时通知同时失联。
 *
 * 这里做兜底：如果"通知使用权"仍然授权着、但进程内没有已连接的监听器，
 * 就主动 requestRebind 把绑定要回来（不需要 adb / 重启）。
 */
object ListenerHealth {

    fun ensureRebindIfEnabled(context: Context) {
        runCatching {
            val cmp = MusicNotificationListener.componentName(context)
            val enabled = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners"
            )?.let { raw ->
                raw.split(":").any {
                    it.equals(cmp.flattenToString(), ignoreCase = true) ||
                            it.contains(cmp.packageName)
                }
            } ?: false

            if (!enabled) return          // 用户没授权 → 请求也没用
            if (MusicNotificationListener.isConnected) return  // 活着 → 不动

            NotificationListenerService.requestRebind(cmp)
        }
    }
}
