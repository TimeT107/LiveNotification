package com.example.livenotification

import java.util.concurrent.ConcurrentHashMap

/**
 * 导航/打车/外卖实时状态仓库（内存版）。
 *
 * 每个目标应用保留最新一条；UI 层（后续接岛/锁屏）通过 [listener] 订阅。
 * 真机样本到位、解析细化后再考虑落盘持久化。
 */
object NavigationStore {

    private val latest = ConcurrentHashMap<String, NavigationNotificationHandler.NavigationData>()

    @Volatile
    var listener: ((NavigationNotificationHandler.NavigationData) -> Unit)? = null

    fun put(data: NavigationNotificationHandler.NavigationData) {
        latest[data.packageName] = data
        listener?.invoke(data)
    }

    fun get(packageName: String): NavigationNotificationHandler.NavigationData? = latest[packageName]

    fun all(): List<NavigationNotificationHandler.NavigationData> = latest.values.toList()

    fun clear(packageName: String) {
        latest.remove(packageName)
    }
}
