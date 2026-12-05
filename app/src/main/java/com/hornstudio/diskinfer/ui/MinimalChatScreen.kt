package com.hornstudio.diskinfer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.GenerationUi
import com.hornstudio.diskinfer.LoadUi
import com.hornstudio.diskinfer.data.EngineMemory
import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.data.SystemStats
import com.hornstudio.diskinfer.i18n.Tr
import java.util.Locale

/**
 * 极简模式：只有一个输入框、发送按钮和生成/系统状态。
 *
 * 不画顶部栏、底部导航、气泡、卡片、Markdown，纯文本流式输出，用来把
 * Compose 的界面开销压到最低。颜色全部取自 MaterialTheme，所以设置里的
 * 主题（跟随系统/浅色/深色）和动态取色会照常生效。
 *
 * 状态区显示：计算到第几层、生成速度、CPU 占用、磁盘读写、内存占用明细。
 */
@Composable
fun MinimalChatScreen(
    modelName: String,
    engineLabel: String,
    loadUi: LoadUi?,
    messages: List<StoredMessage>,
    isGenerating: Boolean,
    generation: GenerationUi?,
    engineReady: Boolean,
    layerProgressSupported: Boolean,
    stats: SystemStats,
    engineMemory: EngineMemory?,
    engineReadMiBs: Double?,
    error: String?,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onExit: () -> Unit,
) {
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    var input by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }
    LaunchedEffect(messages.lastOrNull()?.content?.length) {
        if (messages.isNotEmpty() && isGenerating) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    fun doSend() {
        val text = input.trim()
        if (text.isEmpty() || isGenerating || loadUi != null || !engineReady) return
        keyboard?.hide()
        onSend(text)
        input = ""
    }

    fun fmt1(v: Double?): String = if (v == null || v <= 0.0) "—" else String.format(Locale.US, "%.1f", v)

    // 状态第一行：层进度 / 生成 / 加载 / 错误
    val stateLine: String = when {
        error != null -> error
        loadUi != null -> {
            val pct = (loadUi.progress * 100f).toInt().coerceIn(0, 100)
            "${pct}% · ${loadUi.stage}"
        }
        isGenerating -> {
            val g = generation
            val layer = if (layerProgressSupported && g != null && g.layer >= 0 && g.nLayer > 0) {
                "第 ${(g.layer + 1).coerceAtMost(g.nLayer)}/${g.nLayer} 层 · "
            } else {
                ""
            }
            val tokens = g?.tokens ?: 0
            val elapsed = (g?.elapsedMs ?: 0L) / 1000.0
            if (tokens <= 0) {
                "${layer}${Tr.ui("等待首个 token…")}"
            } else {
                val tps = if (elapsed > 0.1) tokens / elapsed else 0.0
                String.format(
                    Locale.US, "%s%s · %d tok · %.0fs · %.1f t/s",
                    layer, Tr.ui("生成中"), tokens, elapsed, tps,
                )
            }
        }
        engineReady -> Tr.ui("就绪")
        else -> Tr.ui("引擎未启动")
    }

    // 状态第二行：CPU + 磁盘（读速优先用引擎 /metrics 的实时差分，
    // 因为 Android 普通应用读不到 /proc/<pid>/io）
    val readMiBs = engineReadMiBs ?: stats.readMiBs
    val ioLine = buildString {
        append("CPU ")
        append(stats.cpuPercent?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—")
        append("  ·  读 ")
        append(fmt1(readMiBs))
        append(" MB/s  ·  写 ")
        append(fmt1(stats.writeMiBs))
        append(" MB/s")
    }

    // 状态第三行：内存
    val memLine = buildString {
        append("应用 ")
        append(stats.appPssMiB?.let { String.format(Locale.US, "%.1f", it) } ?: "—")
        append("M  ·  引擎 ")
        append(stats.engineRssMiB?.let { String.format(Locale.US, "%.1f", it) } ?: "—")
        append("M  ·  可用 ")
        append(String.format(Locale.US, "%.0f", stats.memAvailMiB))
        append("M/")
        append(String.format(Locale.US, "%.1f", stats.memTotalMiB / 1024.0))
        append("G")
    }

    // 状态第四行：引擎内存明细
    val detailLine: String? = engineMemory?.let { m ->
        buildString {
            append("池 ")
            append(fmt1(m.arenaMiB))
            append("  ·  词表 ")
            append(fmt1(m.vocabMiB))
            if (m.active) {
                append("  ·  KV ")
                append(fmt1(m.kvMiB))
                if (m.probeOk) {
                    append("  ·  运行 ")
                    append(fmt1(m.runtimeMiB))
                }
            }
            append("  ·  峰值 ")
            append(fmt1(m.peakMiB))
            append(" MiB")
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 极简顶栏：只有退出、模型名、引擎名
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onExit) { Text(Tr.ui("退出")) }
                Text(
                    text = modelName.ifBlank { Tr.ui("未选择模型") },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = engineLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }

            // 状态区：层进度 / CPU / 磁盘 / 内存明细
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = stateLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        error != null -> MaterialTheme.colorScheme.error
                        isGenerating -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = ioLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = memLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detailLine != null) {
                    Text(
                        text = detailLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 消息：纯文本，一行一条，没有气泡和圆角卡片
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 2.dp),
            ) {
                if (messages.isEmpty()) {
                    Text(
                        text = if (loadUi != null) {
                            Tr.ui("模型加载中…")
                        } else if (engineReady) {
                            Tr.ui("输入文字开始对话")
                        } else {
                            Tr.ui("引擎未启动")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(messages, key = { it.id }) { message ->
                            val isUser = message.role == "user"
                            Text(
                                text = (if (isUser) Tr.ui("你：") else Tr.ui("AI：")) + message.content,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isUser) {
                                    MaterialTheme.colorScheme.onBackground
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
            }

            // 输入：一个单行输入框 + 发送/停止
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(Tr.ui("输入消息…")) },
                    singleLine = false,
                    maxLines = 3,
                    enabled = loadUi == null,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { doSend() }),
                )
                Spacer(Modifier.width(8.dp))
                if (isGenerating) {
                    Button(onClick = onStop) { Text(Tr.ui("停止")) }
                } else {
                    Button(
                        onClick = { doSend() },
                        enabled = engineReady && loadUi == null && input.isNotBlank(),
                    ) { Text(Tr.ui("发送")) }
                }
            }
        }
    }
}
