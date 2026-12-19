package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.finetune.FineTuneModelSupport
import com.hornstudio.diskinfer.finetune.BackendAvailability
import com.hornstudio.diskinfer.finetune.DatasetInfo
import com.hornstudio.diskinfer.finetune.FineTuneConfig
import com.hornstudio.diskinfer.finetune.FineTuneHolder
import com.hornstudio.diskinfer.finetune.FineTuneLogLevel
import com.hornstudio.diskinfer.finetune.FineTunePhase
import com.hornstudio.diskinfer.finetune.FineTuneUiState
import com.hornstudio.diskinfer.finetune.GgufDims
import com.hornstudio.diskinfer.finetune.TrainDialect
import com.hornstudio.diskinfer.finetune.TrainPoint
import com.hornstudio.diskinfer.finetune.TrainingEstimate
import kotlin.math.abs

/**
 * Fine-tune tab.
 *
 * Pipeline: pick a GGUF + dataset, tune LoRA hyper-parameters, press start. A real
 * training child process is spawned by [com.hornstudio.diskinfer.finetune.FineTuneController];
 * progress/step/loss/log all come from its stdout. There is no simulated training:
 * when no backend binary is installed the backend card explains how to install one and
 * the start action reports what is missing instead of inventing numbers.
 *
 * This file owns no shared state; the Lead only needs to add a navigation entry that
 * calls `FineTuneScreen()` (see docs/finetune-handoff.md).
 */
@Composable
fun FineTuneScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val controller = remember(context) { FineTuneHolder.get(context) }
    var terminalMode by rememberSaveable { mutableStateOf(true) }
    var advancedOpen by rememberSaveable { mutableStateOf(false) }

    val state = controller.state
    val config = controller.config
    val models = controller.models
    val estimate = controller.estimate
    val issues = controller.validationIssues

    val view = LocalView.current
    LaunchedEffect(view, controller) {
        controller.refresh()
        view.findViewTreeLifecycleOwner()?.repeatOnLifecycle(Lifecycle.State.STARTED) {
            controller.monitorSystemStats()
        }
    }

    val datasetPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.importDataset(uri)
    }
    val backendPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.installBackend(uri)
    }

    Column(modifier = modifier.fillMaxSize()) {
        FineTuneHeader(
            terminalMode = terminalMode,
            onModeChange = { terminalMode = it },
        )
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                FineTuneModelCard(
                    models = models,
                    selected = state.model,
                    onSelect = { controller.selectModel(it) },
                    onRefresh = { controller.refresh() },
                )
            }
            item {
                DatasetCard(
                    dataset = state.dataset,
                    importing = state.datasetImporting,
                    onPick = { datasetPicker.launch(arrayOf("*/*")) },
                    onSample = { controller.useSampleDataset() },
                    onClear = { controller.setDataset(null) },
                )
            }
            item {
                HyperParamsCard(
                    config = config,
                    dialect = controller.dialect,
                    onChange = { controller.updateConfig(it) },
                )
            }
            item {
                AdvancedCard(
                    open = advancedOpen,
                    config = config,
                    onToggle = { advancedOpen = !advancedOpen },
                    onChange = { controller.updateConfig(it) },
                    onReset = { controller.resetConfig() },
                )
            }
            item {
                EstimateCard(
                    gguf = state.gguf,
                    estimate = estimate,
                    config = config,
                )
            }
            item {
                BackendCard(
                    availability = state.backend,
                    checking = state.backendChecking,
                    installing = state.backendInstalling,
                    commandPreview = controller.commandPreview,
                    onInstall = { backendPicker.launch(arrayOf("*/*")) },
                    onRefresh = { controller.refreshBackend(force = true) },
                    onRemove = { controller.removeBackend() },
                )
            }
            item {
                StatsCard(
                    state = state,
                )
            }
            item { LicenseNotice() }
        }
        RunBar(
            state = state,
            issues = issues,
            onStart = { controller.start() },
            onStop = { controller.stop() },
        )
        ConsolePanel(
            state = state,
            terminalMode = terminalMode,
            modifier = Modifier.weight(1f),
            onClearLog = { controller.clearLog() },
        )
    }
}

// --------------------------------------------------------------------------- header

@Composable
private fun FineTuneHeader(
    terminalMode: Boolean,
    onModeChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = Tr.ui("LoRA 微调"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = Tr.ui("本地训练 · 数据不离开设备"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ModeToggle(terminalMode = terminalMode, onModeChange = onModeChange)
    }
}

/** Top-right 终端 / 曲线 switch. */
@Composable
private fun ModeToggle(
    terminalMode: Boolean,
    onModeChange: (Boolean) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(Modifier.padding(2.dp)) {
            ModeItem("终端", active = terminalMode) { onModeChange(true) }
            ModeItem("曲线", active = !terminalMode) { onModeChange(false) }
        }
    }
}

@Composable
private fun ModeItem(text: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = if (active) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

// ---------------------------------------------------------------------------- cards

@Composable
private fun SectionCard(
    title: String,
    trailing: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (!trailing.isNullOrBlank()) {
                    Text(
                        text = trailing,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FineTuneModelCard(
    models: List<ModelEntry>,
    selected: ModelEntry?,
    onSelect: (ModelEntry) -> Unit,
    onRefresh: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    SectionCard(
        title = "基础模型（GGUF）",
        trailing = if (models.isEmpty()) "无可用模型" else "${models.size} 个",
    ) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = selected?.displayName
                    ?: if (models.isEmpty()) "没有 qvac 支持的 GGUF" else "选择模型",
                onValueChange = {},
                readOnly = true,
                label = { Text(Tr.ui("模型")) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                supportingText = {
                    Text(
                        text = selected?.let {
                            "${it.arch.ifBlank { "unknown" }} · ${FineTuneModelSupport.quantOf(it) ?: "?"} · ${ModelsRepository.formatSize(it.sizeBytes)}"
                        } ?: Tr.ui("仅显示 Qwen3 / Gemma3 / LLaMA / TinyLlama 且量化为 F32/F16/Q8_0/Q4_0 的 GGUF"),
                    )
                },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                models.forEach { model ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "${model.displayName} · ${model.arch.ifBlank { "unknown" }} · ${FineTuneModelSupport.quantOf(model) ?: "?"}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            onSelect(model)
                            expanded = false
                        },
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (models.isEmpty()) Tr.ui("没有符合 qvac 白名单的 GGUF：需要 Qwen3/Gemma3/LLaMA/TinyLlama + F32/F16/Q8_0/Q4_0") else Tr.ui("仅显示 qvac 支持的架构与量化；主模型库仍保留全部 GGUF 供推理"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "刷新模型列表",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun DatasetCard(
    dataset: DatasetInfo?,
    importing: Boolean,
    onPick: () -> Unit,
    onSample: () -> Unit,
    onClear: () -> Unit,
) {
    SectionCard(
        title = "训练数据集",
        trailing = dataset?.let { if (it.truncated) "已截断统计" else null },
    ) {
        if (dataset == null) {
            Text(
                text = Tr.ui("支持 Chat JSONL（{\"messages\":[…]} 每行一条）或纯文本；文件会复制到 App 私有目录供训练进程读取。"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = dataset.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = dataset.summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (dataset.sample.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = Tr.ui(Tr.f("示例：%s", dataset.sample)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (dataset.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = dataset.error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onPick,
                modifier = Modifier.weight(1f),
                enabled = !importing,
            ) {
                Text(if (dataset == null) Tr.ui("选择数据集") else Tr.ui("更换数据集"))
            }
            OutlinedButton(
                onClick = onSample,
                modifier = Modifier.weight(1f),
                enabled = !importing,
            ) {
                Text(Tr.ui("示例数据"))
            }
        }
        if (dataset != null) {
            TextButton(onClick = onClear, enabled = !importing) { Text(Tr.ui("清除选择")) }
        }
        if (importing) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun HyperParamsCard(
    config: FineTuneConfig,
    dialect: TrainDialect,
    onChange: ((FineTuneConfig) -> FineTuneConfig) -> Unit,
) {
    SectionCard(title = "训练参数") {
        LearningRateSetting(
            value = config.learningRate,
            onCommit = { lr -> onChange { it.copy(learningRate = lr) } },
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(1.0e-4, 5.0e-5, 2.0e-4, 1.0e-3).forEach { lr ->
                FilterChip(
                    selected = abs(config.learningRate - lr) < 1e-12,
                    onClick = { onChange { it.copy(learningRate = lr) } },
                    label = { Text(FineTuneConfig.formatLearningRate(lr)) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NumberSetting(
                label = "步数",
                value = config.steps,
                modifier = Modifier.weight(1f),
                hint = if (dialect == TrainDialect.QVAC_LORA) "进度参考" else "--n-iter",
                onCommit = { steps -> onChange { it.copy(steps = steps) } },
            )
            NumberSetting(
                label = "上下文长度",
                value = config.contextLength,
                modifier = Modifier.weight(1f),
                hint = "tok",
                onCommit = { ctx -> onChange { it.copy(contextLength = ctx) } },
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NumberSetting(
                label = "LoRA rank",
                value = config.loraRank,
                modifier = Modifier.weight(1f),
                hint = "1–256",
                onCommit = { rank -> onChange { it.copy(loraRank = rank) } },
            )
            NumberSetting(
                label = "LoRA alpha",
                value = config.loraAlpha,
                modifier = Modifier.weight(1f),
                hint = "1–512",
                onCommit = { alpha -> onChange { it.copy(loraAlpha = alpha) } },
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (dialect == TrainDialect.QVAC_LORA) {
                Tr.ui("qvac 后端以「轮数」控制训练长度（高级参数里设置），步数用于进度参考。")
            } else {
                Tr.ui("旧版 finetune 以 --n-iter 控制总步数。")
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AdvancedCard(
    open: Boolean,
    config: FineTuneConfig,
    onToggle: () -> Unit,
    onChange: ((FineTuneConfig) -> FineTuneConfig) -> Unit,
    onReset: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggle() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = Tr.ui("高级参数"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (open) Tr.ui("收起") else Tr.ui("展开"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    imageVector = if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (open) "收起高级参数" else "展开高级参数",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            AnimatedVisibility(visible = open) {
                Column {
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        NumberSetting(
                            label = "批大小",
                            value = config.batchSize,
                            modifier = Modifier.weight(1f),
                            hint = "batch",
                            onCommit = { v -> onChange { it.copy(batchSize = v) } },
                        )
                        NumberSetting(
                            label = "训练轮数",
                            value = config.epochs,
                            modifier = Modifier.weight(1f),
                            hint = "epochs",
                            onCommit = { v -> onChange { it.copy(epochs = v) } },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        NumberSetting(
                            label = "线程数",
                            value = config.threads,
                            modifier = Modifier.weight(1f),
                            hint = "CPU",
                            onCommit = { v -> onChange { it.copy(threads = v) } },
                        )
                        NumberSetting(
                            label = "GPU 层数",
                            value = config.gpuLayers,
                            modifier = Modifier.weight(1f),
                            hint = "0 = CPU",
                            onCommit = { v -> onChange { it.copy(gpuLayers = v) } },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    NumberSetting(
                        label = "检查点间隔（步）",
                        value = config.checkpointEvery,
                        hint = "0 = 关闭",
                        onCommit = { v -> onChange { it.copy(checkpointEvery = v) } },
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(Tr.ui("LoRA 目标模块（可多选）"), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    val qvacModules = listOf(
                        "attn_q", "attn_k", "attn_v", "attn_o",
                        "ffn_gate", "ffn_up", "ffn_down", "output",
                    )
                    val selectedModules = config.moduleList().toSet()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        qvacModules.forEach { module ->
                            FilterChip(
                                selected = module in selectedModules,
                                onClick = {
                                    val next = selectedModules.toMutableSet()
                                    if (!next.remove(module)) next.add(module)
                                    onChange { it.copy(loraModules = next.joinToString(",")) }
                                },
                                label = { Text(module) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            Tr.ui(Tr.f("已选 %s 个模块；ffn 模块会增加训练时间。", selectedModules.size)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            onChange { it.copy(loraModules = qvacModules.joinToString(",")) }
                        }) { Text(Tr.ui("全选")) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(Tr.ui("只在 assistant 上计算 loss"), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = Tr.ui("--assistant-loss-only（仅 Chat JSONL 有意义）"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.assistantLossOnly,
                            onCheckedChange = { v -> onChange { it.copy(assistantLossOnly = v) } },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = onReset) { Text(Tr.ui("恢复默认参数")) }
                }
            }
        }
    }
}

@Composable
private fun EstimateCard(
    gguf: GgufDims?,
    estimate: TrainingEstimate?,
    config: FineTuneConfig,
) {
    SectionCard(title = "规模估算", trailing = gguf?.architecture?.let { "arch $it" }) {
        if (gguf == null || estimate == null) {
            Text(
                text = Tr.ui("读不到 GGUF 元数据：确认文件是有效的 GGUF，且模型页可以正常识别架构。"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@SectionCard
        }
        Row {
            MetricItem("模型文件", String.format("%.0f MiB", estimate.modelMiB), Modifier.weight(1f))
            MetricItem("LoRA 参数", String.format("%,d", estimate.loraParams), Modifier.weight(1f))
            MetricItem("额外内存", String.format("%.0f MiB", estimate.extraMiB), Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = Tr.ui(Tr.f("层 %s · 维度 %s · FF %s · ", gguf.layers, gguf.embedding, if (gguf.feedForward > 0) gguf.feedForward else "—")) +
                "Q/KV ${gguf.heads}/${gguf.kvHeads} · rank ${config.loraRank}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = estimate.note,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        estimate.warnings.forEach { warning ->
            Spacer(Modifier.height(2.dp))
            Text(
                text = "· $warning",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun BackendCard(
    availability: BackendAvailability?,
    checking: Boolean,
    installing: Boolean,
    commandPreview: String,
    onInstall: () -> Unit,
    onRefresh: () -> Unit,
    onRemove: () -> Unit,
) {
    var showSteps by rememberSaveable { mutableStateOf(false) }
    var showCommand by rememberSaveable { mutableStateOf(false) }
    val binary = availability?.binary
    SectionCard(
        title = "训练后端",
        trailing = when {
            checking -> "检查中…"
            availability?.available == true -> "已就绪"
            else -> "未安装"
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(
                when {
                    checking -> Color(0xFFF9A825)
                    availability?.available == true -> Color(0xFF2E7D32)
                    else -> MaterialTheme.colorScheme.error
                }
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = when {
                    checking -> Tr.ui("正在检查可用的训练二进制…")
                    availability == null -> Tr.ui("尚未检查")
                    availability.available -> binary?.label ?: Tr.ui("已检测到训练后端")
                    else -> availability.reason
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRefresh, enabled = !checking, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "重新检查训练后端",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (binary != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = binary.path,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (binary.versionLine.isNotBlank()) {
                Text(
                    text = binary.versionLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (availability != null && !availability.available) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = Tr.ui("微调后端不再内置在安装包里。请到 设置 → 可选引擎 导入 finetune 包；本页的「导入训练后端（zip）」只安装训练二进制，不会显示微调 Tab。"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onInstall, enabled = !installing) {
                    Text(if (installing) Tr.ui("导入中…") else Tr.ui("导入训练后端（zip）"))
                }
                OutlinedButton(onClick = { showSteps = !showSteps }, enabled = !installing) {
                    Text(if (showSteps) Tr.ui("收起步骤") else Tr.ui("安装步骤"))
                }
            }
            AnimatedVisibility(visible = showSteps) {
                Column {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        SelectionContainer {
                            Text(
                                text = availability.hint.ifBlank { Tr.ui("未提供安装说明") },
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 16.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                            )
                        }
                    }
                }
            }
        }
        if (availability?.available == true) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showCommand = !showCommand }) {
                    Text(if (showCommand) Tr.ui("收起命令") else Tr.ui("查看命令"))
                }
                if (binary?.path?.contains("finetune/backend") == true) {
                    OutlinedButton(onClick = onRemove) { Text(Tr.ui("删除导入")) }
                }
            }
            AnimatedVisibility(visible = showCommand) {
                Column {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        SelectionContainer {
                            Text(
                                text = commandPreview,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 15.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                            )
                        }
                    }
                }
            }
        }
        if (availability != null && availability.checked.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = Tr.ui(Tr.f("检查路径：%s", availability.checked.joinToString(" · "))),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StatsCard(state: FineTuneUiState) {
    SectionCard(title = "设备状态", trailing = "训练进程 + 应用") {
        Row {
            val cpu = state.stats.cpuPercent?.let { String.format("%.0f%%", it) } ?: "—"
            MetricItem("CPU 占用", cpu, Modifier.weight(1f))
            val mem = if (state.stats.memTotalMiB > 0) {
                String.format("%.0f / %.0f MiB", state.stats.memUsedMiB, state.stats.memTotalMiB)
            } else {
                "—"
            }
            MetricItem("内存占用", mem, Modifier.weight(1.4f))
        }
        Spacer(Modifier.height(8.dp))
        Row {
            val read = state.stats.readMiBs?.let { String.format("%.1f MB/s", it) } ?: "—"
            val write = state.stats.writeMiBs?.let { String.format("%.1f MB/s", it) } ?: "—"
            MetricItem("磁盘读", read, Modifier.weight(1f))
            MetricItem("磁盘写", write, Modifier.weight(1f))
            MetricItem("剩余空间", String.format("%.0f MiB", state.diskFreeMiB), Modifier.weight(1.2f))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = Tr.ui(Tr.f("耗时 %s · 输出 %s", formatElapsed(state.elapsedMs), state.runDir ?: "files/finetune/runs/")),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LicenseNotice() {
    Text(
        text = Tr.ui("训练框架许可：llama.cpp（MIT）· qvac-fabric-llm-finetune（仓库 README 标注 Apache-2.0，") +
            Tr.ui("Android 包 README 标注 MIT）· LoRA（Hu et al., 2021）。") +
            Tr.ui("训练后端由「设置 → 可选引擎」导入（finetune 包）；qvac Android 构建需要 Vulkan 1.2（模拟器可能不满足）。许可与来源见设置关于页。"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        lineHeight = 15.sp,
    )
}

// ------------------------------------------------------------------------ run bar

@Composable
private fun RunBar(
    state: FineTuneUiState,
    issues: List<String>,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            val fraction = state.progressFraction
            when {
                fraction != null -> LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                state.running -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            val subtitle = when {
                state.error != null -> state.error
                issues.isNotEmpty() -> issues.first()
                state.running && state.runDir != null -> "输出：${state.runDir}"
                state.adapterPath != null -> "适配器：${state.adapterPath}"
                state.runDir != null -> "输出目录：${state.runDir}"
                else -> "训练数据不会上传；开始后可在下方终端查看引擎原始输出"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(phaseColor(state.phase))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = state.statusText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = Tr.ui(subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.error != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                when {
                    state.phase == FineTunePhase.STOPPING -> {
                        OutlinedButton(onClick = {}, enabled = false) { Text(Tr.ui("停止中…")) }
                    }
                    state.running -> {
                        OutlinedButton(onClick = onStop) {
                            Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(Tr.ui("停止"))
                        }
                    }
                    else -> {
                        Button(
                            onClick = onStart,
                            colors = ButtonDefaults.buttonColors(),
                            enabled = !state.backendChecking && !state.datasetImporting && !state.backendInstalling,
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(Tr.ui("开始训练"))
                        }
                    }
                }
            }
        }
    }
}

private fun phaseColor(phase: FineTunePhase): Color = when (phase) {
    FineTunePhase.RUNNING, FineTunePhase.STOPPING -> Color(0xFFF9A825)
    FineTunePhase.COMPLETED -> Color(0xFF2E7D32)
    FineTunePhase.FAILED -> Color(0xFFC62828)
    FineTunePhase.STOPPED -> Color(0xFF6D4C41)
    FineTunePhase.IDLE -> Color(0xFF8A8F98)
}

// -------------------------------------------------------------------- console panel

private val TerminalBackground = Color(0xFF0E1116)
private val TerminalInfo = Color(0xFFD5DADF)
private val TerminalSuccess = Color(0xFF7ADFA0)
private val TerminalWarn = Color(0xFFF3C969)
private val TerminalError = Color(0xFFFF8A80)

@Composable
private fun ConsolePanel(
    state: FineTuneUiState,
    terminalMode: Boolean,
    modifier: Modifier = Modifier,
    onClearLog: () -> Unit,
) {
    var autoScroll by rememberSaveable { mutableStateOf(true) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        ConsoleMetric("STEP", if (state.step > 0) state.step.toString() else "—")
                        ConsoleMetric("LOSS", state.loss?.let { String.format("%.4f", it) } ?: "—")
                        ConsoleMetric("LR", state.learningRate?.let { String.format("%.2e", it) } ?: "—")
                        ConsoleMetric(
                            "EPOCH",
                            when {
                                state.epoch <= 0 -> "—"
                                state.epochTotal > 0 -> "${state.epoch}/${state.epochTotal}"
                                else -> state.epoch.toString()
                            },
                        )
                        ConsoleMetric("TIME", formatElapsed(state.elapsedMs))
                    }
                }
                TextButton(onClick = { autoScroll = !autoScroll }) {
                    Text(
                        text = if (autoScroll) Tr.ui("自动滚动") else Tr.ui("已暂停"),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (autoScroll) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                TextButton(onClick = onClearLog) { Text(Tr.ui("清空"), style = MaterialTheme.typography.labelSmall) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (terminalMode) {
                    TerminalView(state = state, autoScroll = autoScroll)
                } else {
                    LossChart(samples = state.samples, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun ConsoleMetric(label: String, value: String) {
    Column {
        Text(
            text = Tr.ui(label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 9.sp,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun TerminalView(state: FineTuneUiState, autoScroll: Boolean) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.log.size, autoScroll) {
        if (autoScroll && state.log.isNotEmpty()) {
            listState.scrollToItem(state.log.size - 1)
        }
    }
    if (state.log.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TerminalBackground),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = Tr.ui("训练引擎的真实输出会显示在这里\n日志同时写入 files/finetune/runs/<run>/train.log"),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF8B949E),
                lineHeight = 16.sp,
            )
        }
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalBackground),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        items(state.log, key = { it.seq }) { line ->
            Text(
                text = line.text,
                color = logColor(line.level),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )
        }
    }
}

private fun logColor(level: FineTuneLogLevel): Color = when (level) {
    FineTuneLogLevel.ERROR -> TerminalError
    FineTuneLogLevel.WARN -> TerminalWarn
    FineTuneLogLevel.SUCCESS -> TerminalSuccess
    FineTuneLogLevel.INFO -> TerminalInfo
}

@Composable
private fun LossChart(samples: List<TrainPoint>, modifier: Modifier = Modifier) {
    if (samples.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = Tr.ui("还没有 loss 数据\n训练开始后，引擎每上报一步就画一个点（不插值、不预测）"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp,
            )
        }
        return
    }
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val minLoss = samples.minOf { it.loss }
    val maxLoss = samples.maxOf { it.loss }
    val last = samples.last()
    Column(modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = Tr.ui("loss 曲线"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = Tr.ui(Tr.f("%s 点 · step %s", samples.size, last.step)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                for (i in 0..4) {
                    val y = h * i / 4f
                    drawLine(
                        color = gridColor,
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1f,
                    )
                }
                val span = (maxLoss - minLoss).coerceAtLeast(1e-6)
                val firstStep = samples.first().step
                val stepSpan = (last.step - firstStep).coerceAtLeast(1)
                val path = Path()
                samples.forEachIndexed { index, point ->
                    val x = if (samples.size == 1) w / 2f else {
                        ((point.step - firstStep).toFloat() / stepSpan.toFloat()) * w
                    }
                    val y = h - (((point.loss - minLoss) / span).toFloat() * h)
                    val clampedY = y.coerceIn(0f, h)
                    if (index == 0) path.moveTo(x, clampedY) else path.lineTo(x, clampedY)
                }
                drawPath(
                    path = path,
                    color = lineColor,
                    style = Stroke(width = 2.5f, cap = StrokeCap.Round),
                )
                val lastX = if (samples.size == 1) {
                    w / 2f
                } else {
                    ((last.step - firstStep).toFloat() / stepSpan.toFloat()) * w
                }
                val lastY = (h - (((last.loss - minLoss) / span).toFloat() * h)).coerceIn(0f, h)
                drawCircle(color = lineColor, radius = 3.5f, center = Offset(lastX, lastY))
            }
            Text(
                text = String.format("%.3f", maxLoss),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopStart),
            )
            Text(
                text = String.format("%.3f", minLoss),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = if (last.step <= samples.first().step) Tr.ui("样本点太少，多跑几步曲线才有意义") else Tr.ui(Tr.f("横轴：step %s → %s", samples.first().step, last.step)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ------------------------------------------------------------------------ settings

@Composable
private fun LearningRateSetting(
    value: Double,
    onCommit: (Double) -> Unit,
) {
    var text by remember(value) { mutableStateOf(FineTuneConfig.formatLearningRate(value)) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            val filtered = raw.filter { ch ->
                ch.isDigit() || ch == '.' || ch == 'e' || ch == 'E' || ch == '-' || ch == '+'
            }.take(12)
            text = filtered
            filtered.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 1.0 }?.let(onCommit)
        },
        label = { Text(Tr.ui("学习率 (LR)")) },
        supportingText = { Text(Tr.ui("例如 0.0001 或 5e-5")) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun NumberSetting(
    label: String,
    value: Int,
    modifier: Modifier = Modifier,
    hint: String? = null,
    onCommit: (Int) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            val filtered = raw.filter { it.isDigit() }.take(9)
            text = filtered
            filtered.toIntOrNull()?.let(onCommit)
        },
        label = { Text(Tr.ui(label)) },
        supportingText = {
            if (hint != null) {
                Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier.fillMaxWidth(),
    )
}

private fun formatElapsed(ms: Long): String {
    if (ms <= 0) return "0s"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0 -> String.format("%d:%02d:%02d", hours, minutes, seconds)
        minutes > 0 -> String.format("%d:%02d", minutes, seconds)
        else -> String.format("%ds", seconds)
    }
}
