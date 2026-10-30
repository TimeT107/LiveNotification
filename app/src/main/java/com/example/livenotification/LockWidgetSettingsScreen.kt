package com.example.livenotification

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.livenotification.lockwidgets.WidgetPalette
import com.example.livenotification.lockwidgets.WidgetPrefs
import kotlinx.coroutines.delay

/**
 * 锁屏小组件设置页。
 *
 * 两件事：
 *   1. 选风格（液态玻璃 / 莫奈色块 / 极简线条）—— 上面直接给一张实色预览，
 *      预览用的是和锁屏上完全同一份 [WidgetPalette]，看到什么就是什么；
 *   2. 选显示哪几张卡（电量 / 日期；第三张固定为「下一个闹钟」）。
 *
 * 保存链路：本进程 prefs → 共享快照文件（widgets.txt）→
 * SystemUI 侧按 mtime 轮询重载，改完回锁屏 1~2 秒生效，不用重启系统界面。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LockWidgetSettingsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val initial = remember(context) { WidgetPrefs.read(context) }

    var enabled by remember { mutableStateOf(initial.enabled) }
    var style by remember { mutableIntStateOf(initial.style) }
    var showBattery by remember { mutableStateOf(initial.showBattery) }
    var showDate by remember { mutableStateOf(initial.showDate) }
    var savedHint by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = true, onBack = onBack)

    val current = WidgetPrefs.Settings(enabled, style, showBattery, showDate)

    // 输入去抖 350ms 再落盘
    LaunchedEffect(current) {
        delay(350)
        WidgetPrefs.save(context, current)
        val ok = WidgetPrefs.pushSnapshot(context, current)
        savedHint = if (ok) "已保存 · 回到锁屏 1~2 秒后生效" else "保存失败：外部目录不可写"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("锁屏小组件", fontWeight = FontWeight.SemiBold) },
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

            // ---------------- 预览 + 开关 ----------------
            WidgetHeroCard(
                enabled = enabled,
                style = style,
                shotBattery = showBattery,
                shotDate = showDate,
                onToggle = { enabled = it },
            )

            // ---------------- 风格 ----------------
            WidgetSectionTitle("样式")
            WidgetCard {
                Text(
                    text = "三种风格都是同一套排版，只是「皮」不同。预览就是锁屏上的真实配色（跟着壁纸取色）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = style == WidgetPrefs.STYLE_GLASS,
                        onClick = { style = WidgetPrefs.STYLE_GLASS },
                        label = { Text("液态玻璃") }
                    )
                    FilterChip(
                        selected = style == WidgetPrefs.STYLE_MONET,
                        onClick = { style = WidgetPrefs.STYLE_MONET },
                        label = { Text("莫奈色块") }
                    )
                    FilterChip(
                        selected = style == WidgetPrefs.STYLE_MINIMAL,
                        onClick = { style = WidgetPrefs.STYLE_MINIMAL },
                        label = { Text("极简线条") }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when (style) {
                        WidgetPrefs.STYLE_MONET -> "三张卡各用一种壁纸主题色实色填充，对比最强，不画模糊，最省电。"
                        WidgetPrefs.STYLE_MINIMAL -> "只留一层薄蒙版和一根发丝描边，大号数字，最不抢壁纸。"
                        else -> "半透明渐变 + 顶部高光描边 + 文字投影，最接近 iOS 锁屏小组件的手感。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // ---------------- 显示内容 ----------------
            WidgetSectionTitle("显示内容")
            WidgetCard {
                WidgetSwitchRow(
                    title = "显示电量卡",
                    subtitle = "1×1，充电时标题变「充电中」",
                    checked = showBattery,
                    onCheckedChange = { showBattery = it }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
                WidgetSwitchRow(
                    title = "显示日期卡",
                    subtitle = "1×1，星期在上、大号日号在下",
                    checked = showDate,
                    onCheckedChange = { showDate = it }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
                Text(
                    text = "第三张卡固定显示下一个闹钟。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            WidgetCard {
                Text(
                    text = savedHint ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

// ============================================================
// 组件
// ============================================================

@Composable
private fun WidgetHeroCard(
    enabled: Boolean,
    style: Int,
    shotBattery: Boolean,
    shotDate: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val palette = remember(context, style) { WidgetPalette.from(context, style) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "小",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "锁屏小组件",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = if (enabled) "已启用 · ${styleLabel(style)}" else "已关闭",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = enabled, onCheckedChange = onToggle)
            }

            Spacer(Modifier.height(14.dp))

            // 1:1:2 —— 和锁屏上的 4 格栅格一致。
            // 外面套一层"假壁纸"：玻璃/极简本来就靠壁纸衬托，
            // 直接画在纯色 surfaceContaier 上会看不出透明度和描边的差别。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.tertiaryContainer,
                            )
                        )
                    )
                    .padding(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(78.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (shotBattery) {
                        WidgetChipPreview(palette, 0, "电池", "88%", Modifier.weight(1f))
                    }
                    if (shotDate) {
                        WidgetChipPreview(palette, 1, "周四", "25", Modifier.weight(1f))
                    }
                    WidgetChipPreview(
                        palette = palette,
                        slot = 2,
                        label = "下一个闹钟",
                        value = "07:30",
                        modifier = Modifier.weight(2f)
                    )
                }
            }
        }
    }
}

/**
 * 一张卡的缩略图。刻意用和锁屏同一份 [WidgetPalette]：
 * 用户在设置里看到的就是等会儿锁屏上会出现的颜色。
 */
@Composable
private fun WidgetChipPreview(
    palette: WidgetPalette,
    slot: Int,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val top = Color(palette.fillTop(slot))
    val bottom = Color(palette.fillBottom(slot))
    val stroke = Color(palette.strokeColor(slot))
    val radius = RoundedCornerShape(if (palette.style == WidgetPrefs.STYLE_MINIMAL) 22.dp else 18.dp)

    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(radius)
            // 极简风格在锁屏上是不画底色的，预览也必须一样，否则会被骗
            .then(
                if (palette.usesFill()) {
                    Modifier.background(Brush.verticalGradient(listOf(top, bottom)))
                } else Modifier
            )
            .then(
                if (palette.usesStroke()) {
                    Modifier.border(0.8.dp, stroke, radius)
                } else Modifier
            )
            .padding(horizontal = 9.dp, vertical = 7.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color(palette.secondaryText(slot)),
                maxLines = 1
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = Color(palette.primaryText(slot)),
                maxLines = 1
            )
        }
    }
}

private fun styleLabel(style: Int): String = when (style) {
    WidgetPrefs.STYLE_MONET -> "莫奈色块"
    WidgetPrefs.STYLE_MINIMAL -> "极简线条"
    else -> "液态玻璃"
}

@Composable
private fun WidgetSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
    )
}

@Composable
private fun WidgetCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun WidgetSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
