package com.example.livenotification.island.config

import android.content.Context
import android.content.Intent
import android.os.Environment

/**
 * 岛配置快照的写入 + 三通道推送。
 *
 * 从 IslandSettingsHost 里抽出来，让非 UI 的调用方（BootReceiver 开机恢复
 * 默认开关等）也能复用同一条"改设置一定生效"的链路：
 *   1. 写共享快照文件（Android/data|media/<包名>/config.txt）
 *   2. 发快照广播（ACTION_CONFIG_SNAPSHOT，带完整文本）
 *   3. 发老通道广播（ACTION_CONFIG_CHANGED）
 *
 * key 列表以 [ConfigSnapshot.buildValues] + [IslandConfig.SNAPSHOT_DEFAULTS]
 * 为唯一来源，绝不手抄 —— 手抄漏键会抹掉某个配置（真机事故）。
 */
object ConfigPush {

    /** 把当前设置写成快照文件，返回快照文本（失败返回 null）。 */
    fun writeSnapshot(context: Context): String? {
        return try {
            val stored = HashMap<String, Any?>()
            runCatching { ConfigStore.get(context)?.all?.forEach { (k, v) -> stored[k] = v } }
            val values = LinkedHashMap(
                ConfigSnapshot.buildValues(stored, IslandConfig.SNAPSHOT_DEFAULTS)
            )
            // ============ 实时通知顺序：抄进快照（不是从 prefs 读）============
            //
            // 顺序存在另一份 prefs（`live_display_order`，见 LiveDisplayOrderSettings），
            // 不在岛的 prefs 里，所以 buildValues 取不到。这里显式填进去，
            // 让"用户在实时通知优先级页排的顺序"成为 SystemUI 侧唯一依据 ——
            // 排序规则只有 LiveDisplayOrderSettings 一处实现，岛不重复实现一遍。
            runCatching {
                values[IslandConfig.KEY_LIVE_ORDER] =
                    com.example.livenotification.LiveDisplayOrderSettings
                        .readOrder(context).joinToString(",")
            }
            val text = ConfigSnapshot.encode(values)

            val written = mutableListOf<String>()
            for (relative in IslandConfig.SNAPSHOT_RELATIVE_PATHS) {
                try {
                    val base = Environment.getExternalStorageDirectory()
                    val file = java.io.File(base, relative)
                    val dir = file.parentFile
                    if (dir != null && !dir.exists()) dir.mkdirs()
                    file.writeText(text, Charsets.UTF_8)
                    written.add(file.absolutePath)
                } catch (_: Throwable) {
                    // 单条路径失败无所谓，继续试下一个
                }
            }

            // 内部存储兜底：外部存储完全不可用时至少留一份
            if (written.isEmpty()) {
                runCatching {
                    java.io.File(context.filesDir, IslandConfig.SNAPSHOT_FILE_NAME)
                        .writeText(text, Charsets.UTF_8)
                }
            }

            text
        } catch (_: Throwable) {
            null
        }
    }

    /** 写快照文件 + 推送快照广播 + 老通道广播。三条通道缺一不可。 */
    fun notifySystemUi(context: Context) {
        runCatching {
            val text = writeSnapshot(context)
            if (text != null) {
                runCatching {
                    context.sendBroadcast(
                        Intent(IslandConfig.ACTION_CONFIG_SNAPSHOT).apply {
                            setPackage("com.android.systemui")
                            putExtra(IslandConfig.EXTRA_SNAPSHOT, text)
                        }
                    )
                }
            }
            context.sendBroadcast(
                Intent(IslandConfig.ACTION_CONFIG_CHANGED).apply {
                    setPackage("com.android.systemui")
                }
            )
        }
    }
}
