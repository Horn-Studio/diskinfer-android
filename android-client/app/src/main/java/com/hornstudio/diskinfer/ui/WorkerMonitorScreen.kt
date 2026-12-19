package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.data.SystemStats
import kotlin.math.roundToInt

/**
 * Forced worker screen while the master owns the inference session.
 * There is intentionally no exit action; only the master can release it.
 */
@Composable
fun WorkerMonitorScreen(
    stats: SystemStats,
    workerRunning: Boolean,
    layerStart: Int,
    layerEnd: Int,
    currentLayer: Int,
    generatedTokens: Int,
    message: String,
) {
    BackHandler(enabled = true) { /* master release only */ }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(Tr.ui("从设备监视器"), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            Tr.ui("主设备正在使用本机算力；本界面在推理期间不能退出，释放由主设备发起。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (workerRunning) Tr.ui("正在工作") else Tr.ui("等待主设备"), style = MaterialTheme.typography.titleLarge)
                Text(
                    if (layerStart >= 0 && layerEnd >= 0) Tr.ui(Tr.f("负责层：%s .. %s", layerStart, layerEnd)) else Tr.ui("负责层：等待调度"),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(Tr.ui(Tr.f("当前计算层：%s", if (currentLayer >= 0) currentLayer.toString() else "—")))
                Text(Tr.ui(Tr.f("已生成 token：%s", generatedTokens)))
            }
        }

        Card {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(Tr.ui("设备状态"), style = MaterialTheme.typography.titleMedium)
                MetricRow("CPU 占用", stats.cpuPercent?.let { "${it.roundToInt()}%" } ?: "—")
                MetricRow("内存", "${stats.memUsedMiB.roundToInt()} / ${stats.memTotalMiB.roundToInt()} MiB")
                MetricRow("磁盘读", stats.readMiBs?.let { "%.2f MB/s".format(it) } ?: "—")
                MetricRow("磁盘写", stats.writeMiBs?.let { "%.2f MB/s".format(it) } ?: "—")
                MetricRow("工作状态", if (workerRunning) "推理中" else "空闲")
            }
        }

        if (message.isNotBlank()) {
            Text(message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
