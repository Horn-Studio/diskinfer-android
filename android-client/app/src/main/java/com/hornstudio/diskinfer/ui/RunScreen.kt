package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.engine.EngineStatus
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun RunScreen(
    model: ModelEntry?,
    engineLabel: String,
    settings: AppSettings,
    messages: List<StoredMessage>,
    isGenerating: Boolean,
    generation: com.hornstudio.diskinfer.GenerationUi?,
    engineStatus: EngineStatus,
    layerProgressSupported: Boolean,
    thinkingSupported: Boolean,
    visionAvailable: Boolean,
    onToggleThinking: () -> Unit,
    onSend: (String, String?, String?, String, String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var imagePath by remember { mutableStateOf<String?>(null) }
    var imageName by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf("") }
    var fileText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var loadingAttachment by remember { mutableStateOf(false) }

    fun loadAttachment(read: () -> Pair<String, String>?, applyResult: (String, String) -> Unit) {
        if (loadingAttachment) return
        loadingAttachment = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { read() }?.let { applyResult(it.first, it.second) }
            } finally {
                loadingAttachment = false
            }
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            loadAttachment({ saveCompressedImage(context, uri) }) { name, path ->
                imagePath = path
                imageName = name
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            loadAttachment({ readTextAttachment(context, uri) }) { name, text ->
                fileName = name
                fileText = text
            }
        }
    }

    val keyboard = LocalSoftwareKeyboardController.current
    // Target the trailing spacer, not the start of a potentially screen-tall reply.
    val endIndex = messages.size
    var follow by remember(endIndex) { mutableStateOf(true) }
    LaunchedEffect(endIndex, isGenerating) {
        if (endIndex == 0) return@LaunchedEffect
        if (follow && !listState.isScrollInProgress) listState.scrollToItem(endIndex)
        if (!isGenerating) return@LaunchedEffect
        // React to actual layout growth, not individual tokens. A drag or fling
        // away from the end suspends following until the user returns there.
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canAdvance) ->
                when {
                    !canAdvance -> follow = true
                    scrolling -> follow = false
                    follow -> listState.scrollToItem(endIndex)
                }
            }
    }

    fun doSend() {
        if (isGenerating || loadingAttachment) return
        if (input.isBlank() && imagePath == null && fileText.isBlank()) return
        // Hide the IME before generation starts. With the keyboard open the
        // fixed top bar + input area + bottom navigation leave the LazyColumn
        // almost no height on 16:9 phones, so streamed assistant text looks
        // invisible until the keyboard is dismissed.
        keyboard?.hide()
        onSend(input.trim(), imagePath, imageName, fileName, fileText)
        input = ""
        imagePath = null
        imageName = ""
        fileName = ""
        fileText = ""
    }

    Column(modifier = modifier.fillMaxSize().imePadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ParamPill(engineLabel, Modifier.weight(1.4f, fill = false))
            ParamPill(model?.displayName ?: "未选模型", Modifier.weight(1.2f, fill = false))
            ParamPill("c ${settings.contextLength}")
        }

        if (isGenerating && generation != null) {
            GenerationProgressRow(
                generation = generation,
                layerProgressSupported = layerProgressSupported,
                engineLabel = engineLabel,
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusDot(MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = when (engineStatus.phase) {
                        com.hornstudio.diskinfer.engine.EnginePhase.READY -> Tr.ui("就绪")
                        com.hornstudio.diskinfer.engine.EnginePhase.STARTING -> Tr.ui("引擎启动中…")
                        com.hornstudio.diskinfer.engine.EnginePhase.ERROR -> Tr.ui("引擎错误")
                        else -> Tr.ui("就绪 · 引擎未启动（发送时自动加载）")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (messages.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 60.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = Tr.ui("还没有对话\n在下面输入问题，引擎会自动加载选中的模型"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 22.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                    }
                } else {
                    itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                        MessageBubble(
                            message = message,
                            fontSp = settings.chatFontSp,
                            streaming = isGenerating && index == endIndex - 1,
                        )
                    }
                    item { Spacer(Modifier.height(1.dp)) }
                }
            }
            if ((!isGenerating || !follow) && listState.canScrollForward && messages.isNotEmpty()) {
                SmallFloatingActionButton(
                    onClick = {
                        scope.launch { listState.animateScrollToItem(endIndex) }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 10.dp),
                ) {
                    Icon(
                        painterResource(com.hornstudio.diskinfer.R.drawable.ic_ms_arrow_downward),
                        contentDescription = "回到底部",
                    )
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                // small floating action row above the text field
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thinkingSupported) {
                        ActionChip(
                            iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_search,
                            label = Tr.ui("深度思考"),
                            contentDescription = if (settings.thinking) Tr.ui("深度思考已开启") else Tr.ui("深度思考已关闭"),
                            active = settings.thinking,
                            enabled = true,
                            onClick = onToggleThinking,
                        )
                    }
                    ActionChip(
                        iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_image,
                        label = Tr.ui("添加图片"),
                        contentDescription = Tr.ui("添加图片"),
                        active = imagePath != null,
                        enabled = visionAvailable && !loadingAttachment,
                        onClick = { imagePicker.launch("image/*") },
                    )
                    ActionChip(
                        iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_attach_file,
                        label = Tr.ui("添加文件"),
                        contentDescription = Tr.ui("添加文件"),
                        active = fileName.isNotBlank(),
                        enabled = !loadingAttachment,
                        onClick = { filePicker.launch("text/*") },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(if (imagePath != null) Tr.ui("输入关于图片的问题…") else Tr.ui("输入消息…")) },
                        prefix = if (imageName.isNotBlank() || fileName.isNotBlank()) {
                            {
                                Text(
                                    text = listOf(imageName, fileName).filter { it.isNotBlank() }.joinToString(" · ") + "  ",
                                    color = Color(0xFF1E88E5),
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        } else null,
                        shape = MaterialTheme.shapes.large,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Send,
                        ),
                        keyboardActions = KeyboardActions(onSend = { doSend() }),
                    )
                    Spacer(Modifier.width(8.dp))
                    if (isGenerating) {
                        FilledTonalButton(onClick = onStop, modifier = Modifier.height(56.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "停止")
                            Spacer(Modifier.width(4.dp))
                            Text(Tr.ui("停止"))
                        }
                    } else {
                        FilledIconButton(
                            onClick = { doSend() },
                            enabled = !loadingAttachment,
                            modifier = Modifier.size(56.dp),
                            shape = CircleShape,
                        ) {
                            Icon(painterResource(com.hornstudio.diskinfer.R.drawable.ic_ms_send), contentDescription = "发送")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionChip(
    iconRes: Int,
    label: String,
    contentDescription: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        color = container,
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(iconRes),
                contentDescription = contentDescription,
                tint = content,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = content,
                maxLines = 1,
            )
        }
    }
}

private fun saveCompressedImage(context: android.content.Context, uri: android.net.Uri): Pair<String, String>? {
    return try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        val dir = File(context.filesDir, "attachments").apply { mkdirs() }
        val name = "img_${System.currentTimeMillis()}.jpg"
        val out = File(dir, name)
        var quality = 90
        val bos = java.io.ByteArrayOutputStream()
        while (true) {
            bos.reset()
            if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, bos)) return null
            if (bos.size() <= 2 * 1024 * 1024 || quality <= 35) break
            quality -= 12
        }
        out.outputStream().use { bos.writeTo(it) }
        val display = queryDisplayName(context, uri) ?: name
        display to out.absolutePath
    } catch (_: Exception) {
        null
    }
}

private fun readTextAttachment(context: android.content.Context, uri: android.net.Uri): Pair<String, String>? {
    return try {
        val name = queryDisplayName(context, uri) ?: "file.txt"
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(256 * 1024)
            val n = input.read(buf)
            if (n <= 0) ByteArray(0) else buf.copyOf(n)
        } ?: return null
        if (bytes.size > 200 * 1024) return null
        name to String(bytes, Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }
}

private fun queryDisplayName(context: android.content.Context, uri: android.net.Uri): String? {
    return try {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }
}
@Composable
private fun GenerationProgressRow(
    generation: com.hornstudio.diskinfer.GenerationUi,
    layerProgressSupported: Boolean,
    engineLabel: String,
) {
    val elapsed = String.format("%.1f", generation.elapsedMs / 1000.0)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            val text = buildString {
                if (generation.prefill) {
                    append("预填充 ${generation.done}/${generation.total} token")
                } else {
                    append("生成中")
                    if (generation.tokens > 0) append(" · ${generation.tokens} tokens")
                }
                if (layerProgressSupported && generation.layerText.isNotBlank()) {
                    append(" · ${generation.layerText}")
                }
                append(" · ${elapsed}s")
                if (!layerProgressSupported) append(" · ${engineLabel}")
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (generation.prefill && generation.total > 0) {
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { (generation.done.toFloat() / generation.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MessageBubble(
    message: StoredMessage,
    fontSp: Int,
    streaming: Boolean,
) {
    val isUser = message.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            color = if (isUser) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            contentColor = if (isUser) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(if (isUser) 0.86f else 0.94f),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (isUser) {
                    if (message.imageName.isNotBlank() || message.fileName.isNotBlank()) {
                        Text(
                            text = listOf(message.imageName, message.fileName)
                                .filter { it.isNotBlank() }
                                .joinToString("  ·  "),
                            color = Color(0xFF64B5F6),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = fontSp.sp),
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    SelectionContainer {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = fontSp.sp),
                            lineHeight = (fontSp * 1.45f).sp,
                        )
                    }
                } else {
                    if (message.reasoning.isNotBlank()) {
                        var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expanded = !expanded }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painter = painterResource(com.hornstudio.diskinfer.R.drawable.ic_ms_psychology),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = Tr.ui("思考过程"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${message.reasoning.length} ${Tr.ui("字")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Icon(
                                painter = painterResource(
                                    if (expanded) com.hornstudio.diskinfer.R.drawable.ic_ms_keyboard_arrow_up
                                    else com.hornstudio.diskinfer.R.drawable.ic_ms_keyboard_arrow_down
                                ),
                                contentDescription = if (expanded) Tr.ui("收起思考") else Tr.ui("展开思考"),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        AnimatedVisibility(visible = expanded) {
                            SelectionContainer {
                                Text(
                                    text = message.reasoning,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = (fontSp - 2).coerceAtLeast(10).sp,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = ((fontSp - 2).coerceAtLeast(10) * 1.45f).sp,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }

                    if (message.content.isNotBlank()) {
                        SelectionContainer {
                            if (streaming) {
                                Text(message.content, fontSize = fontSp.sp, lineHeight = (fontSp * 1.45f).sp)
                            } else {
                                MarkdownText(
                                    markdown = message.content,
                                    fontSize = fontSp.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    } else if (message.reasoning.isNotBlank()) {
                        Text(
                            text = Tr.ui("思考中…"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (message.content.isNotBlank() || message.reasoning.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        if (message.tokens > 0 || message.elapsedMs > 0) {
                            Text(
                                text = metricsText(message),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                    }
                }
            }
        }
    }
}
private fun metricsText(message: StoredMessage): String {
    if (message.tokens <= 0 && message.elapsedMs <= 0) return ""
    val parts = ArrayList<String>()
    if (message.tokens > 0) parts.add("${message.tokens} ${Tr.t("tokens")}")
    if (message.elapsedMs > 0) parts.add("${String.format("%.1f", message.elapsedMs / 1000.0)} s")
    if (message.sPerToken > 0) parts.add("${String.format("%.3f", message.sPerToken)} s/token")
    if (message.firstTokenMs > 0) parts.add("${Tr.t("首token")} ${String.format("%.1f", message.firstTokenMs / 1000.0)} s")
    if (message.stopped) parts.add(Tr.t("已停止"))
    return parts.joinToString(" · ")
}

@Composable
private fun ParamPill(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraSmall,
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
