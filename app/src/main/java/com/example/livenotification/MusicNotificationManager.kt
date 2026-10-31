package com.example.livenotification

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadata
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi


class MusicNotificationManager(
    private val context: Context
) {

    private val manager =
        context.getSystemService(NotificationManager::class.java)

    companion object {
        // v2：旧渠道是 IMPORTANCE_HIGH，每次 re-post 都可能触发 heads-up
        // 「时不时弹一下」。渠道重要性创建后不能调低，只能换新 id 重建。
        private const val CHANNEL_ID = "music_playback_v2"
        private const val LEGACY_CHANNEL_ID = "music_playback"
        private const val SUMMARY_CHANNEL_ID = "music_summary"
        private const val NOTIFICATION_ID = 1003
        private const val SUMMARY_NOTIFICATION_ID = 9999

        private val ICON_SMALL = R.drawable.ic_music

        private const val FALLBACK_COLOR = 0xFFE07A7A.toInt()

        /** 纯进度更新的最小间隔（毫秒）：高频重发会让 chip 文字被隐藏（v9.43） */
        private const val PROGRESS_NOTIFY_INTERVAL_MS = 10_000L
    }

    private var lastHash: Int = 0
    private var lastContentHash: Int = 0
    private var lastNotifyAt: Long = 0L
    private var createdWhen: Long = 0L

    private val colorCache = mutableMapOf<Int, Int>()

    private val handler = Handler(Looper.getMainLooper())
    private var pendingRetry: Runnable? = null

    fun createChannel() {
        recreateChannelWith(NotificationManager.IMPORTANCE_LOW)
    }

    /**
     * 按指定重要性重建音乐渠道（「自定义实时通知优先级」入口）。
     * 已存在渠道的重要性变更会被系统忽略，重建只影响之后发出的通知；
     * 音乐通知秒级刷新，改完立即生效。
     */
    fun recreateChannelWith(importance: Int) {
        // ★ 非破坏性：deleteNotificationChannel 会**连带取消**挂在该渠道上的
        // 全部通知。只有重要性真的要变（优先级设置改档）才走删+建；
        // 同重要性时直接 create 同 id（只更新名称/描述，不取消已挂通知），
        // 否则服务每次启动都会把正在播的音乐通知掐掉一次。
        val existing = runCatching { manager.getNotificationChannel(CHANNEL_ID) }.getOrNull()
        if (existing != null && existing.importance == importance) {
            val mainChannel = NotificationChannel(
                CHANNEL_ID,
                "音乐播放",
                importance
            ).apply {
                description = "正在播放的音乐"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(mainChannel)
            runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
            ensureSummaryChannel()
            return
        }
        if (existing != null) {
            runCatching { manager.deleteNotificationChannel(CHANNEL_ID) }
            // 渠道删除会取消已挂通知；清掉去重 hash，让下一次 show() 必定重发补位
            lastHash = 0
                lastContentHash = 0
                lastNotifyAt = 0L
        }
        // IMPORTANCE_LOW：无声、无震动、不弹 heads-up —— 锁屏 chip 的渲染
        // 只看 requestPromotedOngoing，与渠道重要性无关。
        val mainChannel = NotificationChannel(
            CHANNEL_ID,
            "音乐播放",
            importance
        ).apply {
            description = "正在播放的音乐"
            // 渠道级锁屏可见性也放开：实际生效值 = min(渠道, 通知)，渠道 SECRET/PRIVATE
            // 会把通知级 PUBLIC 压回去
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)                 // ★ 无声音
            enableVibration(false)                // ★ 无震动
        }
        manager.createNotificationChannel(mainChannel)
        // 迁移：删掉旧的 HIGH 渠道（重要性无法原地调低）
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        ensureSummaryChannel()
    }

    private fun ensureSummaryChannel() {
        val summaryChannel = NotificationChannel(
            SUMMARY_CHANNEL_ID,
            " ",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = " "
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(summaryChannel)
    }

    @SuppressLint("NewApi")
    fun show(data: MusicData) {

        // ★ 开关关闭 → 取消通知并退出
        if (!MusicChipPreference.isEnabled(context)) {
            if (lastHash != 0) {
                stop()
            }
            return
        }

        val controller = MediaActionReceiver.currentController
        val metadata = controller?.metadata

        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: data.title

        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?: data.artist

        val albumArt: Bitmap? =
            metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: data.albumArt

        val position = controller?.playbackState?.position ?: 0L
        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        val progressPercent: Int = if (duration > 0) {
            ((position.toFloat() / duration) * 100)
                .toInt()
                .coerceIn(0, 100)
        } else {
            0
        }

        val positionSecond = (position / 1000L).toInt()

        // ⚠ 不能把 albumArt?.hashCode() 放进内容哈希：Bitmap 的 hashCode 是
        // 对象身份哈希，Apple Music 每次取 metadata 都返回新 Bitmap 对象，
        // 会导致 contentHash 每秒都"变化"、节流完全失效（v9.44 真机实测）。
        // 封面变化必然伴随切歌（title/artist 变），这里不参与判重。
        val contentHash = buildString {
            append(title).append('|')
            append(artist).append('|')
            append(data.isPlaying)
        }.hashCode()

        val hash = buildString {
            append(contentHash).append('|')
            append(positionSecond)
        }.hashCode()

        val contentChanged = contentHash != lastContentHash
        if (!contentChanged && hash == lastHash) {
            if (albumArt == null) scheduleCoverRetry(data)
            return
        }

        // ============ 进度更新节流（v9.43，真机实验实锤）============
        //
        // 每 1 秒重发一次通知会让状态栏 chip **永远处于过渡态、文字被整体
        // 隐藏**（只剩音符图标胶囊）；媒体一暂停（更新流停止），文字立刻
        // 回来。所以纯进度 tick 限速：内容没变时最多 4 秒发一次，让 chip
        // 有时间渲染完成。内容变化（切歌/暂停/封面）不受限，立即发。
        val nowMs = System.currentTimeMillis()
        if (!contentChanged && nowMs - lastNotifyAt < PROGRESS_NOTIFY_INTERVAL_MS) {
            return // 不动 lastHash，下个 tick 重新评估
        }
        lastContentHash = contentHash
        lastHash = hash
        lastNotifyAt = nowMs

        if (createdWhen == 0L) {
            createdWhen = System.currentTimeMillis()
        }

        // ★ chip 文字（带省略号版本）
        val chip = chipText(title, artist)
        Log.d("MusicNotif", "chip=$chip, progress=$progressPercent%")

        // ★ 副文本：完整歌名 + 短歌手
        val rawArtist = artist.split("/").firstOrNull()?.trim() ?: artist
        val displayLine = if (title.length + rawArtist.length > 40) {
            // 太长只显示完整歌名
            title
        } else {
            "$title · $rawArtist"
        }

        val controlIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_MEDIA_CONTROL, true)
        }
        val controlPending = PendingIntent.getActivity(
            context,
            0,
            controlIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val albumColor = getAlbumColor(albumArt)

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(ICON_SMALL)
            .setContentTitle(chip)
            // ★ 状态栏 chip 的文字直接吃这个字段（A17 promoted 管线：
            //   Notification.getShortCriticalText() → 模型 shortCriticalText →
            //   OngoingActivityChip 渲染）。不设置时模型为 null，chip 退化成
            //   纯图标胶囊（v9.41 真机 + dumpsys 对照实锤）。
            .setShortCriticalText(chip)
            .setContentText(displayLine)          // ★ 完整歌名
            .setContentIntent(controlPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            // ★ 必须 PUBLIC：锁屏状态芯片遵循锁屏隐私规则，SECRET/PRIVATE 会被
            // 脱敏 —— 芯片没内容、点击也展不开（v9.11 真机实测两个症状同根因）。
            // 通知列表里那行卡仍由 SHADE.ROW.HIDE 隐藏，PUBLIC 不影响「只留 chip」。
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setWhen(createdWhen)
            .setUsesChronometer(false)
            .setGroup("music_group")
            .setGroupSummary(false)
            .setColor(albumColor)
            .setSound(null)          // ★ 无声音
            .setVibrate(null)        // ★ 无震动
            .setDefaults(0)          // ★ 关闭默认提醒
            .apply {
                albumArt?.let { art ->
                    setLargeIcon(
                        android.graphics.drawable.Icon.createWithBitmap(
                            scaleBitmap(art, 256)
                        )
                    )
                }
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setStyle(buildProgressStyle(progressPercent, albumColor))
            builder.setRequestPromotedOngoing(true)
            builder.setShortCriticalText(chip)
        } else {
            builder.setProgress(100, progressPercent, false)
        }

        // 音乐卡走专属效果：CardRestyle 会在系统模板上就地改造成横向卡
        // （封面 + 控制行）。打上豁免标记，让 ChipReplaceHook 的三段式自绘卡
        // 别碰它 —— 否则系统模板根被顶掉，CardRestyle 找不到 tag="progress" 的模板就静默失效。
        ChipCardExtras.markExempt(builder)

        manager.notify(NOTIFICATION_ID, builder.build())

        val summaryBuilder = Notification.Builder(context, SUMMARY_CHANNEL_ID)
            .setSmallIcon(ICON_SMALL)
            .setGroup("music_group")
            .setGroupSummary(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setSound(null)
            .setVibrate(null)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        manager.notify(SUMMARY_NOTIFICATION_ID, summaryBuilder.build())

        if (albumArt == null) scheduleCoverRetry(data)
    }

    private fun scheduleCoverRetry(data: MusicData) {
        pendingRetry?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            val controller = MediaActionReceiver.currentController
            val art = controller?.metadata?.getBitmap(
                MediaMetadata.METADATA_KEY_ALBUM_ART
            ) ?: controller?.metadata?.getBitmap(
                MediaMetadata.METADATA_KEY_ART
            )

            if (art != null) {
                lastHash = 0
                lastContentHash = 0
                lastNotifyAt = 0L
                show(data)
            }
        }
        pendingRetry = r
        handler.postDelayed(r, 300L)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildProgressStyle(
        progress: Int,
        albumColor: Int
    ): Notification.ProgressStyle {

        // 余段提高一点不透明度：卡片底色由专辑色派生，33 段几乎不可见
        val remainingColor = 0x59FFFFFF.toInt()
        val completedLength = progress.coerceIn(1, 99)
        val remainingLength = 100 - completedLength

        return Notification.ProgressStyle()
            .setStyledByProgress(false)
            .setProgress(progress.coerceIn(0, 100))
            .setProgressTrackerIcon(
                android.graphics.drawable.Icon.createWithResource(
                    context,
                    R.drawable.ic_progress_dot
                )
            )
            .setProgressSegments(
                listOf(
                    Notification.ProgressStyle.Segment(completedLength)
                        .setColor(albumColor),
                    Notification.ProgressStyle.Segment(remainingLength)
                        .setColor(remainingColor)
                )
            )
    }

    private fun getAlbumColor(bitmap: Bitmap?): Int {
        if (bitmap == null) return FALLBACK_COLOR

        val key = bitmap.hashCode()
        colorCache[key]?.let { return it }

        val raw = extractDominantColor(bitmap)
        val monetized = monetizeColor(raw)
        colorCache[key] = monetized

        if (colorCache.size > 20) {
            val firstKey = colorCache.keys.first()
            colorCache.remove(firstKey)
        }

        return monetized
    }

    private fun extractDominantColor(bitmap: Bitmap): Int {
        val stepX = (bitmap.width / 32).coerceAtLeast(1)
        val stepY = (bitmap.height / 32).coerceAtLeast(1)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0

        for (y in 0 until bitmap.height step stepY) {
            for (x in 0 until bitmap.width step stepX) {
                val pixel = bitmap.getPixel(x, y)

                val a = (pixel shr 24) and 0xFF
                if (a < 128) continue

                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                val brightness = (r + g + b) / 3
                if (brightness < 30 || brightness > 225) continue

                val max = maxOf(r, g, b)
                val min = minOf(r, g, b)
                val saturation = if (max == 0) 0f else (max - min).toFloat() / max
                if (saturation < 0.15f) continue

                rSum += r
                gSum += g
                bSum += b
                count++
            }
        }

        if (count == 0) return FALLBACK_COLOR

        val r = (rSum / count).toInt().coerceIn(0, 255)
        val g = (gSum / count).toInt().coerceIn(0, 255)
        val b = (bSum / count).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun monetizeColor(raw: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(raw, hsv)
        hsv[1] = 0.45f
        hsv[2] = 0.72f
        return Color.HSVToColor(hsv)
    }

    private fun scaleBitmap(src: Bitmap, maxSize: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxSize && h <= maxSize) return src
        val ratio = maxSize.toFloat() / maxOf(w, h)
        return Bitmap.createScaledBitmap(
            src,
            (w * ratio).toInt(),
            (h * ratio).toInt(),
            true
        )
    }

    fun stop() {
        manager.cancel(NOTIFICATION_ID)
        manager.cancel(SUMMARY_NOTIFICATION_ID)
        lastHash = 0
                lastContentHash = 0
                lastNotifyAt = 0L
        createdWhen = 0L
        pendingRetry?.let { handler.removeCallbacks(it) }
        pendingRetry = null
    }

    private fun chipText(title: String, artist: String): String {
        val titleChip = compress(title)
        if (titleChip.length <= 2 && artist.isNotBlank()) {
            val combined = "$titleChip · $artist"
            val combinedChip = compress(combined)
            if (combinedChip.length > titleChip.length) {
                return combinedChip
            }
        }
        return titleChip
    }

    /**
     * ★ 带省略号版本
     * 中文：4 字不截 / 3 字 + …
     * ASCII：6 字符不截 / 5 字符 + …
     */
    /**
     * 压缩规则（实测）：
     * - 纯 ASCII ≤ 6 字符：不截断
     * - 纯 ASCII 超长：4 字符 + "..." = 7 字符 ❌ 超限
     *                  3 字符 + "..." = 6 字符 ✅ 刚好
     * - 纯中文 ≤ 4 字：不截断
     * - 纯中文超长：4 字硬截断（中文没有 ASCII 省略号，用「…」会混排）
     */
    /**
     * 压缩规则：
     * - 全角字符（CJK 汉字 + 平假名 + 片假名）≤ 4 字：原样
     * - 全角字符 > 4 字：前 4 字硬截断
     * - 纯 ASCII ≤ 6 字符：原样
     * - 纯 ASCII > 6 字符：前 3 字符 + "..."
     * - 空白：返回 "MUSIC"
     */
    private fun compress(text: String): String {

        // ============ 用户可调的字数上限优先 ============
        //
        // 用户反馈"状态芯片太长"并要一个可选项，所以把硬编码的
        // 「中文 4 字 / ASCII 6 字符」规则改成读设置（KEY_CHIP_TEXT_MAX）。
        // 设成 0 才退回下面那套老规则（有些用户就喜欢极短）。
        val max = ChipStyleSettings.textMax(context)
        if (max > 0) {
            val src = text.trim()
            if (src.isEmpty()) return "MUSIC"
            return if (src.length <= max) src else src.take(max) + "…"
        }

        // ★ 全角字符：CJK 汉字 + 平假名 + 片假名
        val fullWidthOnly = text.filter { code ->
            code.code in 0x4E00..0x9FFF ||   // CJK 统一汉字
                    code.code in 0x3040..0x309F ||   // 平假名
                    code.code in 0x30A0..0x30FF ||   // 片假名
                    code.code in 0xFF66..0xFF9D      // 半角片假名
        }
        if (fullWidthOnly.isNotEmpty()) {
            return fullWidthOnly.take(4)
        }

        // 纯 ASCII
        val asciiOnly = text.filter { it.code in 0x20..0x7E }.trim()
        if (asciiOnly.isNotEmpty()) {
            return if (asciiOnly.length <= 6) {
                asciiOnly
            } else {
                asciiOnly.take(3) + "..."
            }
        }

        return "MUSIC"
    }
}