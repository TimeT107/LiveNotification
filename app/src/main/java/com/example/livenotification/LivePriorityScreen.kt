package com.example.livenotification

import android.app.NotificationManager
import android.widget.Toast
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
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.livenotification.island.config.ConfigPush

/**
 * 「自定义实时通知优先级」设置页（管理页子页面）。
 *
 * 三组渠道各自独立调档：低（静默）/ 中（无提示音）/ 高（悬浮提醒）。
 * 锁屏 chip 与展开卡的渲染只看 requestPromotedOngoing，与渠道重要性无关，
 * 所以调低不会让 chip 消失，只会安静下来。
 */
@Composable
fun LivePriorityScreen() {
    val context = LocalContext.current

    // 当前档位（进入时读一次；改动后本地立即刷新）
    val levels = remember {
        mutableStateMapOf<String, Int>().apply {
            LivePrioritySettings.ALL_GROUPS.associateWithTo(this) {
                LivePrioritySettings.readImportance(context, it)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ================= 显示顺序（多个实时通知并存时最优先显示谁） =================
        Text(
            text = "显示顺序",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "多个实时通知同时活跃时，只有顺序最靠前且活跃的一组上屏显示" +
                    "（锁屏 chip / 小岛），其余组自动让位；排在前面的一组结束后，" +
                    "下一组会在几秒内自动补位。用箭头调整顺序。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                val order = remember { mutableStateOf(LiveDisplayOrderSettings.readOrder(context)) }
                order.value.forEachIndexed { idx, group ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${idx + 1}. ${LiveDisplayOrderSettings.groupLabel(group)}",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f)
                        )
                        androidx.compose.material3.TextButton(
                            enabled = idx > 0,
                            onClick = {
                                val list = order.value.toMutableList().apply {
                                    add(idx - 1, removeAt(idx))
                                }
                                order.value = list
                                LiveDisplayOrderSettings.writeOrder(context, list)
                                // 顺序也决定"锁屏岛显示哪一条"，所以要把快照推给 SystemUI，
                                // 否则改完顺序要等下次进设置页/重启 SystemUI 才生效。
                                ConfigPush.notifySystemUi(context)
                            }
                        ) { Text("↑") }
                        androidx.compose.material3.TextButton(
                            enabled = idx < order.value.size - 1,
                            onClick = {
                                val list = order.value.toMutableList().apply {
                                    add(idx + 1, removeAt(idx))
                                }
                                order.value = list
                                LiveDisplayOrderSettings.writeOrder(context, list)
                                ConfigPush.notifySystemUi(context)
                            }
                        ) { Text("↓") }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "音乐不参与排序 —— 由媒体会话独立驱动。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ================= 提醒强度（原有功能保留） =================
        Text(
            text = "调整各类实时通知的提醒强度。锁屏 chip 与展开卡不受影响，" +
                    "调低只是不响铃、不悬浮。改动几秒内生效。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        for (group in LivePrioritySettings.ALL_GROUPS) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        text = LivePrioritySettings.groupLabel(group),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = LivePrioritySettings.groupDesc(group),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((level, label) in listOf(
                            LivePrioritySettings.LEVEL_LOW to "低（静默）",
                            LivePrioritySettings.LEVEL_MID to "中（无提示音）",
                            LivePrioritySettings.LEVEL_HIGH to "高（悬浮）",
                        )) {
                            FilterChip(
                                selected = levels[group] == level,
                                onClick = {
                                    levels[group] = level
                                    LivePrioritySettings.writeImportance(context, group, level)
                                    LivePrioritySettings.apply(context, group)
                                    Toast.makeText(
                                        context,
                                        "已应用：${LivePrioritySettings.groupLabel(group)} → " +
                                                LivePrioritySettings.levelName(level),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "说明：「高」= 允许悬浮提醒（heads-up 由系统按场景决定）；" +
                    "「中」= 发出提示但不悬浮；「低」= 完全静默只进通知栏。渠道重要性" +
                    "不能原地修改，这里按新档位重建渠道，正在显示的通知会在下次刷新时切换。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
