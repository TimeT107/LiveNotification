package com.example.livenotification.bubble

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.example.livenotification.ui.theme.LiveNotificationDemoTheme
import kotlinx.coroutines.flow.first

/**
 * 气泡展开后的界面（Compose 版）。
 *
 * ============ 这一版为什么重做 ============
 *
 * 旧版是「标题 + 一段拼好的纯文本 + 输入框 + 一个大按钮」—— 信息层级只有一层，
 * 多条消息糊成一坨，看起来像调试面板而不是聊天界面。
 *
 * 新版按真正的会话界面排：
 *  · 顶栏：应用图标 + 会话名 + 来源应用名 + 关闭；
 *  · 正文：逐条消息气泡（群聊显示发送者、时间右对齐），贴底、可滚动；
 *  · 底部：胶囊输入框 + 圆形发送键（源应用没给 RemoteInput 时整行不出现）；
 *  · 最底：一个低存在感的「打开应用」，避免抢走回复入口。
 *
 * 职责保持不变：
 *  1. **真回复**：把原通知 reply action 的 PendingIntent + resultKey 透传进来，
 *     用 RemoteInput 填进 fillIn Intent 再 send（微信/QQ 当自己的直接回复收）。
 *  2. **实时刷新**：同一会话来了新消息时服务端广播 ACTION_BUBBLE_UPDATED，就地刷新。
 */
class BubbleActivity : ComponentActivity() {

    companion object {
        private const val TAG = "BubbleNotify"

        const val EXTRA_PACKAGE_NAME = "package_name"
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SHORTCUT_ID = "shortcut_id"

        /** 源应用名（"微信" / "QQ"），顶栏副标题用 */
        const val EXTRA_APP_LABEL = "app_label"

        /** 是否群聊（决定要不要显示发送者名字） */
        const val EXTRA_IS_GROUP = "is_group"

        /**
         * 通知里 MessagingStyle 的「我」是谁。
         * 用来把用户自己发的话靠右显示 —— 不然聊天记录左右全在一边，
         * 一眼看不出哪句是自己说的。取不到就全部按"对方"处理。
         */
        const val EXTRA_ME_NAME = "me_name"

        /**
         * 结构化消息列表，每条是 `sender\u0000正文\u0000时间戳`。
         * 没有它（旧路径）就退回把 [EXTRA_TEXT] 按行拆开。
         */
        const val EXTRA_MESSAGES = "messages"

        /** 原通知里那条"回复"动作的 PendingIntent（源应用创建，我们只负责发送） */
        const val EXTRA_REPLY_PENDING_INTENT = "reply_pending_intent"

        /** RemoteInput 的结果 key，回复结果要挂在这个 key 上 */
        const val EXTRA_REPLY_RESULT_KEY = "reply_result_key"

        /** 服务端在会话有新消息时发的广播 */
        const val ACTION_BUBBLE_UPDATED = "com.example.livenotification.action.BUBBLE_UPDATED"
    }

    private var sourcePackage: String = ""
    private var shortcutId: String? = null

    /** MessagingStyle 里的"我"，用来判断哪条是自己发的 */
    private var meName: String = ""

    private val titleState = mutableStateOf("")
    private val appLabelState = mutableStateOf("")
    private val isGroupState = mutableStateOf(false)
    private val messagesState = mutableStateOf<List<ChatLine>>(emptyList())
    private val iconState = mutableStateOf<ImageBitmap?>(null)
    private val canReplyState = mutableStateOf(false)

    private var replyPendingIntent: PendingIntent? = null
    private var replyResultKey: String? = null

    /** 会话更新广播：同一会话来了新消息时，把展开中的内容就地刷新 */
    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            // 只认自己这条会话：一个 Activity 只代表一个气泡
            if (intent.getStringExtra(EXTRA_SHORTCUT_ID) != shortcutId) return
            Log.d(TAG, "气泡内容刷新：${intent.getStringExtra(EXTRA_TITLE)}")
            applyContent(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sourcePackage = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        if (sourcePackage.isNullOrEmpty()) {
            // 桌面长按图标点进来的快捷方式没有正文，直接关掉，别留个空白页
            finish()
            return
        }
        shortcutId = intent.getStringExtra(EXTRA_SHORTCUT_ID)

        // 标题旁边挂上原应用的图标，一眼看出这是微信还是 QQ 的气泡
        runCatching {
            val drawable = packageManager.getApplicationIcon(sourcePackage)
            iconState.value = drawable.toBitmap(64, 64).asImageBitmap()
        }.onFailure { Log.w(TAG, "读取原应用图标失败 pkg=$sourcePackage", it) }

        appLabelState.value = runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    sourcePackage, android.content.pm.PackageManager.ApplicationInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(sourcePackage, 0)
            }
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault("")

        applyContent(intent)

        setContent {
            LiveNotificationDemoTheme {
                BubbleChatScreen(
                    title = titleState.value,
                    appLabel = appLabelState.value,
                    isGroup = isGroupState.value,
                    messages = messagesState.value,
                    appIcon = iconState.value,
                    canReply = canReplyState.value,
                    onClose = { finish() },
                    onOpenApp = { openChatApp(sourcePackage) },
                    onSendReply = { text -> sendReply(text) },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ACTION_BUBBLE_UPDATED)
        // targetSdk 34+ 注册非系统广播必须显式声明导出性，这里是应用内广播
        ContextCompat.registerReceiver(
            this, updateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        runCatching { unregisterReceiver(updateReceiver) }
        super.onStop()
    }

    /** 会话标题 + 消息正文（正文是多条历史拼起来的） */
    private fun applyContent(source: Intent) {
        titleState.value = source.getStringExtra(EXTRA_TITLE).orEmpty()
        isGroupState.value = source.getBooleanExtra(EXTRA_IS_GROUP, false)
        source.getStringExtra(EXTRA_ME_NAME)?.takeIf { it.isNotEmpty() }?.let { meName = it }
        source.getStringExtra(EXTRA_APP_LABEL)?.takeIf { it.isNotEmpty() }?.let {
            appLabelState.value = it
        }
        messagesState.value = parseMessages(
            source.getStringArrayListExtra(EXTRA_MESSAGES),
            source.getStringExtra(EXTRA_TEXT)
        )
        source.parcelable(EXTRA_REPLY_PENDING_INTENT, PendingIntent::class.java)
            ?.let { replyPendingIntent = it }
        source.getStringExtra(EXTRA_REPLY_RESULT_KEY)?.takeIf { it.isNotEmpty() }
            ?.let { replyResultKey = it }
        canReplyState.value = replyPendingIntent != null && !replyResultKey.isNullOrEmpty()
    }

    /**
     * 结构化消息 → UI 行。没有结构化数据（旧路径 / 系统缓存了旧 Intent）时
     * 退回把纯文本按行拆开，保证任何情况下都能显示。
     */
    private fun parseMessages(structured: List<String>?, fallbackText: String?): List<ChatLine> {
        if (!structured.isNullOrEmpty()) {
            return structured.mapNotNull { raw ->
                val parts = raw.split('\u0000')
                val text = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val sender = parts.getOrNull(0)?.takeIf { it.isNotBlank() }
                ChatLine(
                    sender = sender,
                    text = text,
                    time = parts.getOrNull(2)?.toLongOrNull() ?: 0L,
                    isMe = meName.isNotEmpty() && sender == meName,
                )
            }
        }
        return fallbackText
            ?.lineSequence()
            ?.filter { it.isNotBlank() }
            ?.map { ChatLine(null, it.trim(), 0L) }
            ?.toList()
            ?: emptyList()
    }

    private fun sendReply(text: String) {
        val pendingIntent = replyPendingIntent ?: return
        val resultKey = replyResultKey ?: return
        if (text.isEmpty()) return

        val fillIn = Intent()
        val results = Bundle().apply { putCharSequence(resultKey, text) }
        // 只要 resultKey 一致就行，这里重建一个 RemoteInput 只是为了让平台把结果
        // 按正确的 key 挂到 fillIn Intent 上。
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(resultKey).build()),
            fillIn,
            results
        )
        RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT)

        try {
            pendingIntent.send(this, 0, fillIn)
            Toast.makeText(this, "已发送", Toast.LENGTH_SHORT).show()
            // 回完不关面板：用户接着聊的概率更高，而且旧版一关就只能重新展开
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "回复失败：回复动作已失效", e)
            Toast.makeText(this, "发送失败，会话可能已过期", Toast.LENGTH_SHORT).show()
            openChatApp(sourcePackage)
        } catch (t: Throwable) {
            Log.w(TAG, "回复失败", t)
            Toast.makeText(this, "发送失败，会话可能已过期", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 打开原应用。
     *
     * 在**我们的 Activity 里** send 别人的 PendingIntent 会被 Android 12+ 的 BAL
     * 拒绝（且静默丢弃），所以这里只用 launcher 入口打开应用。
     * 真正"在气泡里显示原应用界面"的路径见 BubbleSettings.expandSourceApp。
     */
    private fun openChatApp(pkg: String) {
        if (pkg.isEmpty()) {
            finish()
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
        if (launchIntent == null) {
            Toast.makeText(this, "未找到该应用", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        launchIntent.flags =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        startActivity(launchIntent)
        finish()
    }

    @Suppress("DEPRECATION", "UNCHECKED_CAST")
    private fun <T : Parcelable> Intent.parcelable(key: String, clazz: Class<T>): T? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(key, clazz)
        } else {
            getParcelableExtra(key) as? T
        }
}

/** 一条要显示的消息（sender 为 null 表示解析不出是谁发的） */
private data class ChatLine(
    val sender: String?,
    val text: String,
    val time: Long,
    /** 是"我"发的 —— 靠右显示、用强调色 */
    val isMe: Boolean = false,
)

@Composable
private fun BubbleChatScreen(
    title: String,
    appLabel: String,
    isGroup: Boolean,
    messages: List<ChatLine>,
    appIcon: ImageBitmap?,
    canReply: Boolean,
    onClose: () -> Unit,
    onOpenApp: () -> Unit,
    onSendReply: (String) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxSize()) {
            BubbleHeader(
                title = title,
                appLabel = appLabel,
                appIcon = appIcon,
                onClose = onClose,
            )

            MessageList(
                messages = messages,
                isGroup = isGroup,
                modifier = Modifier.weight(1f),
            )

            if (canReply) {
                Composer(onSend = onSendReply)
            } else {
                // 源应用没给回复动作（不是会话型通知）时，别留一段空白，
                // 明确告诉用户"这里回不了，去应用里回"，否则看着像面板缺了一块
                Text(
                    text = "该应用未提供快捷回复",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    textAlign = TextAlign.Center,
                )
            }
            TextButton(
                onClick = onOpenApp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
            ) {
                Icon(
                    Icons.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (appLabel.isNotEmpty()) "在 $appLabel 中打开" else "打开应用",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun BubbleHeader(
    title: String,
    appLabel: String,
    appIcon: ImageBitmap?,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            if (appIcon != null) {
                Image(
                    bitmap = appIcon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (appLabel.isNotEmpty()) {
                Text(
                    appLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onClose) {
            Icon(
                Icons.Filled.Close,
                contentDescription = "关闭",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MessageList(
    messages: List<ChatLine>,
    isGroup: Boolean,
    modifier: Modifier = Modifier,
) {
    val state = rememberLazyListState()
    // 新消息进来贴底（气泡面板本身不高，用户关心的是最后一条）
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            runCatching { state.animateScrollToItem(messages.lastIndex) }
        }
    }
    if (messages.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                "没有可显示的内容",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        state = state,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(messages) { index, line ->
            val prev = messages.getOrNull(index - 1)
            // 同一个人的连续消息只显示一次名字，避免刷屏
            val showSender = isGroup && !line.isMe && line.sender != null && prev?.sender != line.sender
            Column(Modifier.fillMaxWidth()) {
                if (showSender) {
                    Text(
                        line.sender.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 12.dp, bottom = 3.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    // 自己发的靠右上，对方的靠左 —— 一眼分得清谁说的
                    horizontalArrangement = if (line.isMe) Arrangement.End else Arrangement.Start,
                ) {
                    Surface(
                        color = if (line.isMe) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        shape = RoundedCornerShape(
                            topStart = 18.dp,
                            topEnd = 18.dp,
                            bottomStart = if (line.isMe) 18.dp else 6.dp,
                            bottomEnd = if (line.isMe) 6.dp else 18.dp,
                        ),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Text(
                                line.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (line.isMe) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (line.time > 0L) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    formatTime(line.time),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (line.isMe) {
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Composer(onSend: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        TextField(
            value = input,
            onValueChange = { input = it },
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp, max = 120.dp),
            placeholder = { Text("回复…", style = MaterialTheme.typography.bodyMedium) },
            shape = RoundedCornerShape(24.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(
                onSend = {
                    if (input.isNotBlank()) {
                        onSend(input.trim())
                        input = ""
                    }
                }
            ),
            maxLines = 4,
        )
        Spacer(Modifier.width(8.dp))
        FilledIconButton(
            onClick = {
                if (input.isNotBlank()) {
                    onSend(input.trim())
                    input = ""
                }
            },
            enabled = input.isNotBlank(),
            modifier = Modifier.size(48.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "发送")
        }
    }
}

/** 只显示时:分；跨天的老消息补上日期，避免"今天/昨天"分不清 */
private fun formatTime(epochMillis: Long): String {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = epochMillis }
    val now = java.util.Calendar.getInstance()
    val hh = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.HOUR_OF_DAY))
    val mm = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.MINUTE))
    val sameDay = cal.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
        cal.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        "$hh:$mm"
    } else {
        val mo = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.MONTH) + 1)
        val d = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.DAY_OF_MONTH))
        "$mo-$d $hh:$mm"
    }
}
