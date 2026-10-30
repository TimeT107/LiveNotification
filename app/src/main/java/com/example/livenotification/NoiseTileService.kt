package com.example.livenotification

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 降噪快捷磁贴（控制中心）。
 *
 * 点击在 降噪 → 通透 → 关闭 → 降噪 之间循环切换，直接走 [BudsClient]
 * 的 RFCOMM 通道（未连接时先自动连接，首次点击大约 2.5 秒生效）。
 *
 * 线程模型：蓝牙连接 + 写帧是阻塞 IO，放后台线程；qsTile 只在主线程摸。
 * 点击后先乐观把磁贴刷成下一个档位（用户要的是"点一下立刻有反应"），
 * 后台发送完成后用真实状态再刷一次（失败就回落）。
 */
class NoiseTileService : TileService() {

    private val main = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val next = nextMode()
        // 乐观反馈：磁贴立刻变成下一个档位
        main.post { showMode(next, connecting = true) }

        Thread {
            val result = runCatching {
                if (BudsClient.currentMode == -1) {
                    BudsClient.connect()
                }
                BudsClient.setModeFast(next)
            }.getOrElse { "发送失败：${it.message}" }

            BudsControlSettings.writeForcedMode(applicationContext, next)
            main.post {
                val actual = BudsClient.currentMode
                if (actual == -1 && result.startsWith("发送失败")) {
                    // 连接/发送失败：磁贴显示未连接态，档位回落
                    showMode(-1, connecting = false)
                } else {
                    showMode(if (actual == -1) next else actual, connecting = false)
                }
            }
        }.start()
    }

    /** 降噪 → 通透 → 关闭 → 降噪 循环 */
    private fun nextMode(): Int = when (BudsClient.currentMode) {
        BudsClient.MODE_ANC -> BudsClient.MODE_PASS
        BudsClient.MODE_PASS -> BudsClient.MODE_OFF
        else -> BudsClient.MODE_ANC
    }

    private fun showMode(mode: Int, connecting: Boolean) {
        val tile = qsTile ?: return
        when {
            connecting -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "切换中…"
            }
            mode == -1 -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "点按连接耳机"
            }
            else -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = BudsClient.modeName(mode)
            }
        }
        tile.updateTile()
    }

    private fun refreshTile() {
        val mode = BudsClient.currentMode
        showMode(if (mode == -1) -1 else mode, connecting = false)
    }
}
