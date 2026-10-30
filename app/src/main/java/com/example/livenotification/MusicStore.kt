package com.example.livenotification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/**
 * 当前音乐播放状态的全局单例
 * - current：当前播放中（暂停超过 5 分钟视为无效）
 * - lastPlayed：最后播放过的媒体，不受 5 分钟限制
 *
 * lastPlayed 现在会持久化到 SharedPreferences（title/artist/packageName/albumArt），
 * 这样 App 冷启动后首页音乐卡片仍能显示「上次播放」的内容，不会凭空消失。
 */
object MusicStore {

    private const val PAUSE_KEEP_MS = 5 * 60 * 1000L

    private const val PREFS = "music_store"
    private const val KEY_TITLE = "last_title"
    private const val KEY_ARTIST = "last_artist"
    private const val KEY_PKG = "last_pkg"
    private const val KEY_ART = "last_album_art"

    @Volatile
    private var current: MusicData? = null

    // ★ 新增：最后播放过的媒体（不随时间失效）
    @Volatile
    private var lastPlayed: MusicData? = null

    private val listeners = mutableListOf<() -> Unit>()

    /** 更新音乐信息（播放或暂停时都会调用） */
    fun update(data: MusicData) {
        current = data
        lastPlayed = data          // ★ 每次更新都记录
        notifyChange()
    }

    /** 手动清除音乐状态（例如 App 被卸载或主动停止） */
    fun clear() {
        current = null
        notifyChange()
    }

    /**
     * 获取当前音乐信息
     * 如果暂停超过 5 分钟，返回 null 并自动清除
     */
    fun get(): MusicData? {
        val data = current ?: return null

        if (!data.isPlaying && data.lastPauseTime > 0) {
            val elapsed = System.currentTimeMillis() - data.lastPauseTime
            if (elapsed > PAUSE_KEEP_MS) {
                clear()
                return null
            }
        }

        return data
    }

    /**
     * ★ 新增：获取最后播放过的媒体
     * 不受 5 分钟限制，只要播放过就一直保留
     * 首页音乐卡片用它做兜底
     */
    fun getLastPlayed(): MusicData? = lastPlayed

    /** 是否有正在播放的音乐（严格判定，不含暂停中） */
    fun isPlaying(): Boolean = current?.isPlaying == true

    // ============== 持久化（App 冷启动后恢复「上次播放」） ==============

    /** 把 lastPlayed 的核心字段落盘（由有 Context 的调用方在 update 后调用） */
    fun saveLastPlayed(context: Context) {
        val data = lastPlayed ?: return
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit()
                .putString(KEY_TITLE, data.title)
                .putString(KEY_ARTIST, data.artist)
                .putString(KEY_PKG, data.packageName)
            data.albumArt?.let { bmp ->
                val baos = ByteArrayOutputStream()
                if (bmp.compress(Bitmap.CompressFormat.PNG, 80, baos)) {
                    editor.putString(KEY_ART, android.util.Base64.encodeToString(
                        baos.toByteArray(), android.util.Base64.NO_WRAP))
                }
            }
            editor.apply()
        } catch (_: Exception) {
        }
    }

    /** 冷启动时恢复「上次播放」；内存里已有则不动 */
    fun restoreLastPlayed(context: Context) {
        if (lastPlayed != null) return
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val title = prefs.getString(KEY_TITLE, null) ?: return
            val artist = prefs.getString(KEY_ARTIST, "") ?: ""
            val pkg = prefs.getString(KEY_PKG, "") ?: ""
            var art: Bitmap? = null
            prefs.getString(KEY_ART, null)?.let { b64 ->
                val bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
                art = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
            lastPlayed = MusicData(
                title = title,
                artist = artist,
                albumArt = art,
                packageName = pkg,
                isPlaying = false,
                sessionToken = null,
                lastPauseTime = 0L
            )
        } catch (_: Exception) {
        }
    }

    // ============== 监听器 ==============

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChange() {
        listeners.toList().forEach { it() }
    }
}