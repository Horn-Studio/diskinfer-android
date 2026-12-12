package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import com.hornstudio.diskinfer.R
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.EngineMemory
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.ParallelModelConfig
import com.hornstudio.diskinfer.data.SystemStats
import com.hornstudio.diskinfer.engine.EnginePhase
import com.hornstudio.diskinfer.engine.EngineStatus

@Composable
fun HomeScreen(
    models: List<ModelEntry>,
    selectedModel: ModelEntry?,
    settings: AppSettings,
    engineLabel: String,
    status: EngineStatus,
    onAddModel: () -> Unit,
    onAddRemoteModel: () -> Unit = {},
    parallelModels: List<ParallelModelConfig> = emptyList(),
    onStartParallel: (ParallelModelConfig) -> Unit = {},
    onOpenParallelConfig: (ParallelModelConfig) -> Unit = {},
    onSaveParallelConfig: (ParallelModelConfig) -> Unit = {},
    onOpenModelSearch: () -> Unit,
    onSelectModel: (ModelEntry) -> Unit,
    onSetVisionTower: (String?) -> Unit,
    onDeleteModel: (ModelEntry) -> Unit,
    onRenameModel: (ModelEntry, String) -> Unit,
    loadUi: com.hornstudio.diskinfer.LoadUi?,
    engineLoaded: Boolean,
    loadHighlight: Boolean,
    systemStats: SystemStats,
    engineMemory: EngineMemory? = null,
    engineReadMiBs: Double? = null,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onApiCopy: () -> Unit = {},
    modifier: Modifier = Modifier,
 ) {
    var showAddChoice by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ModelEntry?>(null) }
    var editingParallel by remember { mutableStateOf<ParallelModelConfig?>(null) }
    var parallelExpanded by remember { mutableStateOf(false) }
    val ggufModels = models.filter { !it.isVision }
    val visionModels = models.filter { it.isVision }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StatusHero(
                settings = settings,
                selectedModel = selectedModel,
                engineLabel = engineLabel,
                status = status,
                loadUi = loadUi,
                engineLoaded = engineLoaded,
                loadHighlight = loadHighlight,
                onLoadModel = onLoadModel,
                onUnloadModel = onUnloadModel,
                onOpenChat = onOpenChat,
                onOpenSettings = onOpenSettings,
            )
        }

        item { SystemStatusCard(stats = systemStats, engineMemory = engineMemory, engineReadMiBs = engineReadMiBs) }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = Tr.ui("模型库"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (ggufModels.isEmpty()) Tr.ui("空") else Tr.ui(Tr.f("%s 个", ggufModels.size)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = { showAddChoice = true }, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_ms_add), contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(Tr.ui("添加模型"))
                }
                FilledTonalButton(onClick = onOpenModelSearch, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_ms_search), contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(Tr.ui("搜索模型"))
                }
            }
            if (showAddChoice) {
                AlertDialog(
                    onDismissRequest = { showAddChoice = false },
                    title = { Text(Tr.ui("添加模型")) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(Tr.ui("选择模型来源"), style = MaterialTheme.typography.bodyMedium)
                            FilledTonalButton(
                                onClick = {
                                    showAddChoice = false
                                    onAddModel()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(Tr.ui("从本地文件选择")) }
                            FilledTonalButton(
                                onClick = {
                                    showAddChoice = false
                                    onAddRemoteModel()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(Tr.ui("从 DiscInfer 桌面端获取")) }
                            Text(
                                Tr.ui("桌面端打开「远程连接」后，这里填 IP 即可搜索并添加模型。"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showAddChoice = false }) { Text(Tr.ui("取消")) }
                    },
                )
            }
        }

        if (ggufModels.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    shape = MaterialTheme.shapes.large,
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = Tr.ui("还没有模型"),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = Tr.ui("点「添加模型」选择一个 GGUF 文件。\n首次使用需要授予文件访问权限。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            items(ggufModels, key = { it.id }) { model ->
                ModelCard(
                    model = model,
                    selected = model.id == selectedModel?.id,
                    onClick = { onSelectModel(model) },
                    onDelete = { onDeleteModel(model) },
                    onRename = { renameTarget = model },
                )
            }
        }

        if (parallelModels.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { parallelExpanded = !parallelExpanded }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        Tr.ui("并行模型"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(Tr.ui(Tr.f("%s 个 · %s", parallelModels.size, if (parallelExpanded) Tr.t("收起") else Tr.t("展开"))), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (parallelExpanded) {
                items(parallelModels, key = { "parallel-${it.id}" }) { cfg ->
                    ParallelModelCard(
                        config = cfg,
                        onClick = { editingParallel = cfg },
                    )
                }
            }
        }

        if (visionModels.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = Tr.ui("视觉塔 (mmproj)"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = Tr.ui("选一个跟随当前模型"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(visionModels, key = { it.id }) { tower ->
                ModelCard(
                    model = tower,
                    selected = selectedModel?.visionTowerId == tower.id,
                    onClick = {
                        onSetVisionTower(if (selectedModel?.visionTowerId == tower.id) null else tower.id)
                    },
                    onDelete = { onDeleteModel(tower) },
                    onRename = { renameTarget = tower },
                )
            }
        }

        if (settings.apiEnabled) {
            item {
                ApiCard(settings = settings, status = status, onCopy = onApiCopy)
            }
        }

    }

    renameTarget?.let { target ->
        var newName by remember(target.id) { mutableStateOf(target.displayName) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(Tr.ui("重命名模型")) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text(Tr.ui("显示名称")) },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newName.isNotBlank()) onRenameModel(target, newName.trim())
                        renameTarget = null
                    }
                ) { Text(Tr.ui("保存")) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(Tr.ui("取消")) }
            },
        )
    }
    editingParallel?.let { cfg ->
        ParallelConfigDialog(
            config = cfg,
            onDismiss = { editingParallel = null },
            onSave = { updated ->
                editingParallel = null
                onSaveParallelConfig(updated)
            },
        )
    }
}

@Composable
private fun ParallelConfigDialog(
    config: ParallelModelConfig,
    onDismiss: () -> Unit,
    onSave: (ParallelModelConfig) -> Unit,
) {
    var host by remember { mutableStateOf(config.host) }
    var port by remember { mutableStateOf(config.port.toString()) }
    var split by remember { mutableStateOf(config.split.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Tr.ui("修复并行模型")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(Tr.ui("副设备 IP / 端口 / 分界"), style = MaterialTheme.typography.labelMedium)
                OutlinedTextField(host, { host = it }, label = { Text(Tr.ui("副设备 IP")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text(Tr.ui("端口")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(split, { split = it.filter(Char::isDigit) }, label = { Text(Tr.ui("层分界")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    config.copy(
                        host = host.trim(),
                        port = port.toIntOrNull() ?: config.port,
                        split = split.toIntOrNull() ?: config.split,
                        online = false,
                    )
                )
            }) { Text(Tr.ui("保存")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Tr.ui("取消")) } },
    )
}

@Composable
private fun StatusHero(
    settings: AppSettings,
    selectedModel: ModelEntry?,
    engineLabel: String,
    status: EngineStatus,
    loadUi: com.hornstudio.diskinfer.LoadUi?,
    engineLoaded: Boolean,
    loadHighlight: Boolean,
    onLoadModel: () -> Unit,
    onUnloadModel: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ready = status.phase == EnginePhase.READY
    val starting = status.phase == EnginePhase.STARTING
    val statusColor = when {
        ready -> Color(0xFF2E7D32)
        starting -> Color(0xFFF9A825)
        status.phase == EnginePhase.ERROR -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(46.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = when {
                            loadUi != null -> Tr.ui("模型加载中…")
                            ready -> Tr.ui("引擎已就绪")
                            starting -> Tr.ui("引擎加载中…")
                            status.phase == EnginePhase.ERROR -> Tr.ui("引擎启动失败")
                            else -> Tr.ui("引擎未启动")
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = engineLabel,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                StatusDot(statusColor)
            }

            Spacer(Modifier.height(16.dp))
            Row {
                MetricItem("当前模型", selectedModel?.displayName ?: "未选择", Modifier.weight(1.3f))
                MetricItem(
                    "内存池",
                    if (settings.lowMemoryMode) "4 MiB · 省内存" else if (settings.arenaAuto) Tr.ui("自动") else "${settings.arenaMiB} MiB",
                    Modifier.weight(0.9f),
                )
                MetricItem(
                    "上下文",
                    "${settings.effectiveContextLength} tok" + if (settings.lowMemoryMode) " · 省内存" else "",
                    Modifier.weight(0.8f),
                )
            }
            if (loadUi != null) {
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { loadUi.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${(loadUi.progress * 100).toInt()}% · ${loadUi.stage}",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = String.format("%.1fs", loadUi.elapsedMs / 1000.0),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (loadUi.detail.isNotBlank()) {
                    Text(
                        text = loadUi.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            if (loadHighlight) {
                Text(
                    text = Tr.ui("请先加载模型，再发送消息"),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onLoadModel,
                    modifier = Modifier.weight(1f),
                    enabled = selectedModel != null && loadUi == null,
                    colors = if (loadHighlight) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary,
                            contentColor = MaterialTheme.colorScheme.onTertiary,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (loadUi != null) Tr.ui("加载中…") else Tr.ui("加载模型"))
                }
                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_ms_settings), contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(Tr.ui("设置"))
                }
            }
            if (engineLoaded || status.phase == EnginePhase.READY || loadUi != null) {
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = onUnloadModel,
                    enabled = loadUi == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(Tr.ui("卸载模型"))
                }
            }
        }
    }


}

private fun fmtMem(mib: Double): String =
    if (mib >= 100.0) String.format("%.0f MiB", mib) else String.format("%.1f MiB", mib)

@Composable
private fun engineBreakdown(stats: SystemStats, mem: EngineMemory?): String? {
    if (mem == null) return null
    val peak = stats.enginePeakMiB ?: mem.peakMiB
    val head = if (peak > 0) "${Tr.ui("峰值")} ${fmtMem(peak)}  ·  " else ""
    val parts = ArrayList<String>(6)
    parts += "${Tr.ui("内存池")} ${fmtMem(mem.arenaMiB)}"
    parts += "${Tr.ui("词表/元数据")} ${fmtMem(mem.vocabMiB)}"
    if (mem.active) {
        // the engine holds a llama_context right now: KV cache and compute buffers are resident
        parts += "${Tr.ui("KV 缓存")} ${fmtMem(mem.kvMiB)}${if (mem.kvEstimated) " ≈" else ""}"
        if (mem.probeOk) parts += "${Tr.ui("运行缓冲")} ${fmtMem(mem.runtimeMiB)}"
    }
    parts += "${Tr.ui("其它")} ≈${fmtMem(mem.otherMiB)}"
    val body = head + parts.joinToString("  ·  ")
    if (mem.active || !mem.probeOk) return body
    // idle: show what the next generation will add on top
    return body + "\n" + "${Tr.ui("生成时加")} KV ${fmtMem(mem.kvMiB)}${if (mem.kvEstimated) " ≈" else ""} · " +
        "${Tr.ui("运行缓冲")} ${fmtMem(mem.runtimeMiB)}"
}

@Composable
private fun SystemStatusCard(stats: SystemStats, engineMemory: EngineMemory?, engineReadMiBs: Double? = null) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = Tr.ui("手机状态"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = Tr.ui("应用 + 推理引擎"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row {
                val cpu = stats.cpuPercent?.let { String.format("%.0f%%", it) } ?: "—"
                MetricItem("CPU 占用", cpu, Modifier.weight(1f))
                val mem = if (stats.memTotalMiB > 0) {
                    String.format("%.0f / %.0f MiB", stats.memUsedMiB, stats.memTotalMiB)
                } else {
                    "—"
                }
                MetricItem("内存占用", mem, Modifier.weight(1.4f))
            }
            Spacer(Modifier.height(8.dp))
            Row {
                val readMiBs = engineReadMiBs ?: stats.readMiBs
        val read = readMiBs?.let { String.format("%.1f MB/s", it) } ?: "—"
                val write = stats.writeMiBs?.let { String.format("%.1f MB/s", it) } ?: "—"
                MetricItem("磁盘读", read, Modifier.weight(1f))
                MetricItem("磁盘写", write, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Row {
                MetricItem(
                    Tr.ui("应用"),
                    stats.appPssMiB?.let { fmtMem(it) } ?: "—",
                    Modifier.weight(1f),
                )
                MetricItem(
                    Tr.ui("推理引擎"),
                    (stats.engineRssMiB ?: engineMemory?.rssMiB)?.let { fmtMem(it) } ?: "—",
                    Modifier.weight(1.2f),
                )
                MetricItem(
                    Tr.ui("可用"),
                    if (stats.memTotalMiB > 0) fmtMem(stats.memAvailMiB) else "—",
                    Modifier.weight(1f),
                )
            }
            val breakdown = engineBreakdown(stats, engineMemory)
            if (breakdown != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = Tr.ui("引擎明细"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = breakdown,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ApiCard(settings: AppSettings, status: EngineStatus, onCopy: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = Tr.ui("API 服务"),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCopy) { Text(Tr.ui("复制地址")) }
            }
            InfoRow(
                "端口",
                "${settings.apiPort}",
                valueColor = if (status.phase == EnginePhase.READY) Color(0xFF2E7D32) else null,
            )
            InfoRow("绑定", if (settings.apiLan) "0.0.0.0（局域网）" else "127.0.0.1（本机）")
            InfoRow(
                "地址",
                "http://${if (settings.apiLan) "0.0.0.0" else "127.0.0.1"}:${settings.apiPort}/v1",
            )
        }
    }
}
