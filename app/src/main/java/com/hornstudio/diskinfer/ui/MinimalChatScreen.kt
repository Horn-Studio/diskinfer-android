package com.hornstudio.diskinfer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.engine.EnginePhase
import com.hornstudio.diskinfer.engine.EngineStatus
import com.hornstudio.diskinfer.i18n.Tr

/**
 * 极简模式：只有一个输入框、发送按钮和生成状态。
 *
 * 不画顶部栏、底部导航、气泡、卡片、Markdown，纯文本流式输出，用来把
 * Compose 的界面开销压到最低。颜色全部取自 MaterialTheme，所以设置里的
 * 主题（跟随系统/浅色/深色）和动态取色会照常生效。
 */
@Composable
fun MinimalChatScreen(
    modelName: String,
    engineLabel: String,
    status: EngineStatus,
    loadUi: LoadUi?,
    messages: List<StoredMessage>,
    isGenerating: Boolean,
    generation: GenerationUi?,
    engineReady: Boolean,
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

            // 消息：纯文本，一行一条，没有气泡和圆角卡片
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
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

            // 状态行：加载进度 / 生成状态 / 错误 / 就绪
            Text(
                text = when {
                    error != null -> error
                    loadUi != null -> {
                        val pct = (loadUi.progress * 100f).toInt().coerceIn(0, 100)
                        "${pct}% · ${loadUi.stage}"
                    }
                    isGenerating -> {
                        val tokens = generation?.tokens ?: 0
                        val elapsed = (generation?.elapsedMs ?: 0L) / 1000.0
                        if (tokens <= 0) {
                            Tr.ui("等待首个 token…")
                        } else {
                            val tps = if (elapsed > 0.1) tokens / elapsed else 0.0
                            String.format(
                                java.util.Locale.US,
                                "%s · %d tok · %s · %.1ft/s",
                                Tr.ui("生成中"),
                                tokens,
                                String.format(java.util.Locale.US, "%.0fs", elapsed),
                                tps,
                            )
                        }
                    }
                    engineReady -> Tr.t("就绪")
                    else -> Tr.ui("引擎未启动")
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (error != null) {
                    MaterialTheme.colorScheme.error
                } else if (isGenerating) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
            )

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
