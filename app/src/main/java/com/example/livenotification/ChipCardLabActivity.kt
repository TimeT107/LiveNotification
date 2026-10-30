package com.example.livenotification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 实时通知卡片的实验台。
 *
 * 存在的理由：「点状态栏 chip 之后弹出来的那张卡」只有在真机上、有真实通知时才看得到，
 * 而等一趟行程或一个快递来验证样式太慢。这里直接发一条带同样 promoted 标记的通知，
 * 点 chip 就能看到自绘卡片，改一版看一眼。
 */
class ChipCardLabActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 支持 `am start ... --es demo <label>` 直接触发某条演示通知，
        // 便于 adb 自动化验证（UI 按钮定位在真机上常漂移）。
        val demoLabel = intent.getStringExtra("demo")
        val postSystem = intent.getBooleanExtra("system", false)
        if (demoLabel != null || postSystem) {
            if (postSystem) {
                ChipCardDemo.postSystemTemplate(this)
            } else {
                demos.firstOrNull { it.label == demoLabel }?.let {
                    ChipCardDemo.post(this, it.card, it.critical, it.label)
                }
            }
            finish()
            return
        }

        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    LabScreen(onBack = { finish() })
                }
            }
        }
    }
}

private data class ChipDemo(val label: String, val card: ChipCard, val critical: String)

private val demos = listOf(
    ChipDemo(
        label = "高铁 · 行程中",
        critical = "G1234",
        card = ChipCard(
            iconRes = R.drawable.ic_chip_train,
            title = "G1234",
            tag = "二等座 12A",
            subtitle = "北京西 → 上海虹桥",
            trailing = "12:28",
            progress = 62,
            footLeft = "已过济南西 · 运行 3 小时",
            footRight = "距到达 1 小时 05 分",
            accent = ChipCard.TRAIN,
        ),
    ),
    ChipDemo(
        label = "航班 · 待登机",
        critical = "CA1832",
        card = ChipCard(
            iconRes = R.drawable.ic_chip_flight,
            title = "CA1832",
            tag = "T2 · C12",
            subtitle = "首都T2 → 虹桥T2",
            trailing = "14:30",
            progress = 30,
            footLeft = "值机已完成 · 座位 32A",
            footRight = "登机口 20 分钟后关闭",
            accent = ChipCard.FLIGHT,
        ),
    ),
    ChipDemo(
        label = "快递 · 待取件",
        critical = "EXPRESS",
        card = ChipCard(
            iconRes = R.drawable.ic_chip_package,
            title = "待取件 3 件",
            tag = "菜鸟驿站",
            subtitle = "丰巢快递柜 · A-12-3",
            trailing = "今天",
            progress = -1,
            footLeft = "取件码 8-2-3051",
            footRight = "顺丰 · 中通 · 京东",
            accent = ChipCard.EXPRESS,
        ),
    ),
    ChipDemo(
        label = "验证码 · 5 分钟",
        critical = "482913",
        card = ChipCard(
            iconRes = R.drawable.ic_chip_key,
            title = "482913",
            tag = "5 分钟内有效",
            subtitle = "来自 10690300 中国银行",
            trailing = "04:32",
            progress = -1,
            footLeft = "验证码已复制到剪贴板",
            accent = ChipCard.VERIFY,
        ),
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LabScreen(onBack: () -> Unit) {
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("实时通知卡片", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
            )
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "怎么验证",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "点下面任意一条 → 回到桌面或直接看状态栏，左上角会出现一个胶囊（chip）" +
                            "→ 点那个胶囊，弹出来的就是这里画的那张卡。\n\n" +
                            "这张卡由应用自己的 RemoteViews 渲染，没有改系统，所以" +
                            "「点 chip 展开的样式」从这里就能完全控制。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            demos.forEach { demo ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                demo.label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "${demo.card.title} · ${demo.card.subtitle}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                            )
                        }
                        Spacer(Modifier.height(0.dp))
                        FilledTonalButton(onClick = {
                            ChipCardDemo.post(context, demo.card, demo.critical, demo.label)
                        }) {
                            Text("发送")
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            // 对照：不带任何自定义视图的纯系统 ProgressStyle。
            // 目的：验证「自定义 RemoteViews 会取消 chip 资格」这一根因 ——
            // 点它若状态栏出 chip，而上面的自绘卡不出，就实锤了互斥关系。
            OutlinedButton(
                onClick = { ChipCardDemo.postSystemTemplate(context) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("发一条「纯系统模板」对照（看 chip 是否出现）")
            }

            Spacer(Modifier.height(4.dp))
            OutlinedButton(
                onClick = { ChipCardDemo.cancel(context) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("撤掉这条通知")
            }

            Text(
                "提示：验证码这类不需要进度条的通知，卡片会自动省掉进度行，" +
                    "高度和其他卡一样齐。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(32.dp))
        }
    }
}

/**
 * 发一条带 promoted 标记的演示通知。
 *
 * 关键不在文案，而在于 [Notification.Builder.setRequestPromotedOngoing] 与
 * [ChipCardViews.attach] 的组合：前者让系统在状态栏给一个 chip，后者决定点开之后长什么样。
 */
object ChipCardDemo {

    private const val CHANNEL_ID = "chip_lab"
    private const val NOTIFICATION_ID = 9101
    private const val TAG = "ChipCardDemo"

    fun post(context: Context, card: ChipCard, critical: String, label: String = "") {
        ensureChannel(context)

        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(card.title)
            .setContentText(card.subtitle)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            // 刻意不设 setOnlyAlertOnce：实验台要的是「每发一次都能看到悬浮卡」，
            // 真实通知那边仍然开着它，避免反复打扰
            .setAutoCancel(false)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_PROGRESS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            // 只有纯 ASCII、长度很短的文本才会被系统接受成 chip 上的标签
            builder.setShortCriticalText(critical)
        }

        // 注意：这里刻意不用 ProgressStyle。它会在 build() 阶段无条件重绘 contentView，
        // 把下面挂的自定义视图整个盖掉（真机验证过：通知栏显示的是系统模板）。
        // 进度改用基础的 setProgress，既能保留 chip 资格，又不抢视图。
        if (card.progress >= 0) {
            builder.setProgress(100, card.progress.coerceIn(0, 100), false)
        }

        ChipCardViews.attach(builder, context, card)

        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, builder.build())

        android.util.Log.d(TAG, "已发送演示通知：$label / $critical")
    }

    /**
     * 对照通知：完全走系统模板，不碰任何 setCustom* 方法。
     *
     * 若这条能出 chip、而 [post] 的自绘卡不能，就证明 AOSP 里
     * 「containsCustomViews() → 不 promoted」这条硬约束真的在这台设备上生效。
     */
    fun postSystemTemplate(context: Context) {
        ensureChannel(context)

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("高铁 G1234 行程中")
            .setContentText("北京西 → 上海虹桥")
            .setOngoing(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_PROGRESS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            builder.setShortCriticalText("G1234")
        }

        // 系统模板 + 进度：满足 hasPromotableStyle()，且不引入自定义视图
        builder.setProgress(100, 62, false)

        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, builder.build())

        android.util.Log.d(TAG, "已发送纯系统模板对照通知（无自定义视图）")
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "实时通知卡片实验", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "用于预览实时通知的自绘卡片"
            }
        )
    }
}
