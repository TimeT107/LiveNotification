package com.example.livenotification

import android.content.Intent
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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * 「导航抓取诊断」页（管理页子页面）。
 *
 * 解决一个具体痛点：hook 链断在哪一段，界面上完全看不出来 ——
 * 三种情况（作用域没勾 / 命中但没过滤到 / 解析不出）显示的是同一个兜底卡片。
 * 这里把三段证据直接摆出来。
 */
@Composable
fun NaviProbeScreen() {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }

    // 每秒刷新一次（数据源在 hook 进程，只能轮询本进程内存）
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }

    val hello = remember(tick) { NaviProbe.hello }
    val count = remember(tick) { NaviProbe.sampleCount }
    val lastParse = remember(tick) { NaviProbe.lastParse }
    val samples = remember(tick) { NaviProbe.snapshot() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "高德导航的转向信息（「91米后右转 / 进入立秋路」）不在通知里，" +
                    "要靠 hook 高德进程才能拿到。这条链路有三段，任何一段断了，" +
                    "卡片都会退回「步行导航中」。这页就是给三段做体检的。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // ============ ① hook 是否装进高德进程 ============
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (hello != null)
                    MaterialTheme.colorScheme.surfaceVariant
                else MaterialTheme.colorScheme.errorContainer
            )
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    text = if (hello != null) "① 高德进程：钩子已装载 ✓"
                    else "① 高德进程：没有收到心跳 ✗",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                if (hello != null) {
                    Text(
                        text = "时间 ${NaviProbe.formatTime(hello.at)} · 进程 ${hello.process}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    Text(
                        text = "说明钩子根本没在高德里跑起来，后面两段自然都是空的。\n" +
                                "检查顺序：\n" +
                                "1. LSPosed → 模块 → LiveNotification → 作用域，勾上「高德地图」\n" +
                                "2. 强制停止高德（或在最近任务里划掉）后重新打开\n" +
                                "3. 回本页看这一行是否变绿",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // ============ ② 命中片段 ============
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    text = "② 回传命中：$count 条",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (count == 0)
                        "一条都没抓到 —— 说明过滤条件（米/右转/进入…）没匹配上高德的文案，\n" +
                                "或者高德用的是原生渲染（Canvas/native），需要换抓取点。\n" +
                                "开一次导航再回来看。"
                    else "下面每条都带了来源方法和解析结果，解析失败的那条最有价值。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ============ ③ 最近解析 ============
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    text = "③ 最近一次解析",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = lastParse.ifBlank { "（还没有成功解析过）" },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // ============ 样本列表 ============
        if (samples.isNotEmpty()) {
            Text(
                text = "最近的原始片段（最新在上）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            samples.forEach { s ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            text = "${NaviProbe.formatTime(s.at)} · ${s.kind}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = s.raw.take(300),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        if (s.parsed.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "↳ ${s.parsed}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                try {
                    val f = NaviProbe.buildReport(context)
                    val uri = CrashLogCollector.shareUri(context, f)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "LiveNotification 导航抓取诊断")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, "分享诊断报告"))
                } catch (e: Throwable) {
                    error = "分享失败：${e.message}"
                }
            }) { Text("分享诊断报告") }

            OutlinedButton(onClick = {
                NaviProbe.clear()
                tick++
            }) { Text("清空记录") }
        }

        Text(
            text = "提示：报告里包含每条的原始片段和解析结果，出问题时直接分享给开发者即可，" +
                    "不必再抓 logcat。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
