package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.R
import com.hornstudio.diskinfer.api.ApiKeyEntry
import com.hornstudio.diskinfer.api.ApiKeyStatus
import com.hornstudio.diskinfer.api.ApiManager
import com.hornstudio.diskinfer.api.ApiRelayConfig
import com.hornstudio.diskinfer.api.ApiRelayStatus
import com.hornstudio.diskinfer.api.ApiSourceKind
import com.hornstudio.diskinfer.api.ApiSourceProbe
import com.hornstudio.diskinfer.api.ExposedModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full screen API relay manager:
 *
 *  - model sources: local engine endpoint + external OpenAI compatible API
 *  - /v1/models discovery with multi-select exposure + custom model ids
 *  - sk- key generation / revocation / deletion
 *  - relay server start/stop (top right), port + LAN binding, live status
 *
 * Integration: render this screen as the Scaffold content while the app bars
 * are hidden (MainActivity already does this via `showApiManager`); the
 * Screen owns its own top bar (start/stop lives at the top right) and a
 * BackHandler.  Window insets are provided by the hosting Scaffold; if this
 * composable is ever rendered outside a Scaffold, wrap it with
 * `Modifier.safeDrawingPadding()`.
 */
@Composable
fun rememberApiManager(): ApiManager {
    val context = LocalContext.current
    return remember(context) { ApiManager.get(context) }
}

@Composable
fun ApiManagerScreen(
    manager: ApiManager = rememberApiManager(),
    onBack: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val config = manager.config
    val status = manager.status
    val running = status.running
    val starting = status.starting

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { manager.refreshEngineHint() }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader(
                subtitle = when {
                    running -> "运行中 · 端口 ${status.port} · ${config.exposed.size} 个模型"
                    starting -> "正在启动…"
                    status.lastError != null -> "已停止 · 上次错误"
                    else -> "已停止 · 默认端口 ${config.port}"
                },
                statusColor = relayStatusColor(status),
                running = running,
                starting = starting,
                onBack = onBack,
                onToggle = {
                    if (running || starting) manager.stopRelay() else manager.startRelay()
                },
            )
            HorizontalDivider()

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                manager.banner?.let { message ->
                    item {
                        BannerCard(message = message, onDismiss = { manager.clearBanner() })
                    }
                }

                item {
                    SectionHeader(
                        title = "中继服务",
                        iconRes = R.drawable.ic_api_manager,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                item {
                    ServerCard(manager = manager, config = config, status = status, context = context)
                }

                item {
                    SectionHeader(
                        title = "模型来源",
                        trailing = "${config.exposed.size} 个已暴露",
                        iconRes = R.drawable.ic_ms_database,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                item {
                    SourceCard(
                        manager = manager,
                        kind = ApiSourceKind.LOCAL,
                        probe = manager.localProbe,
                        config = config,
                        onOpenSettings = onOpenSettings,
                    )
                }
                item {
                    SourceCard(
                        manager = manager,
                        kind = ApiSourceKind.EXTERNAL,
                        probe = manager.externalProbe,
                        config = config,
                        onOpenSettings = onOpenSettings,
                    )
                }

                item {
                    SectionHeader(
                        title = "API 密钥",
                        trailing = "${config.activeKeyCount} 个可用",
                        iconRes = R.drawable.ic_ms_bolt,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                item { KeyGeneratorCard(manager = manager) }
                items(config.keys, key = { it.id }) { key ->
                    KeyCard(manager = manager, key = key, context = context)
                }

                item {
                    SectionHeader(
                        title = "接入方式",
                        iconRes = R.drawable.ic_ms_info,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                item { UsageCard(config = config, status = status, context = context) }
            }
        }
    }
}

@Composable
private fun ScreenHeader(
    subtitle: String,
    statusColor: Color,
    running: Boolean,
    starting: Boolean,
    onBack: () -> Unit,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) { Text(Tr.ui("返回")) }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(statusColor)
                Spacer(Modifier.width(7.dp))
                Text(
                    text = Tr.ui("API 中继"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = Tr.ui(subtitle),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Button(onClick = onToggle) {
            Text(if (running) Tr.ui("停止") else if (starting) Tr.ui("取消") else Tr.ui("启动"))
        }
    }
}

@Composable
private fun relayStatusColor(status: ApiRelayStatus): Color = when {
    status.running -> Color(0xFF2E7D32)
    status.starting -> Color(0xFFF9A825)
    status.lastError != null -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}

@Composable
private fun BannerCard(message: String, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = Tr.ui(message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) { Text(Tr.ui("关闭")) }
        }
    }
}

// ---------------------------------------------------------------------- server

@Composable
private fun ServerCard(
    manager: ApiManager,
    config: ApiRelayConfig,
    status: ApiRelayStatus,
    context: Context,
) {
    val busy = status.running || status.starting
    val port = if (busy) status.port else config.port
    val endpoint = "http://127.0.0.1:$port/v1"
    val engineHint = manager.engineHint
    var portText by remember(config.port) { mutableStateOf(config.port.toString()) }
    val portValue = portText.toIntOrNull()
    val portValid = portValue != null && portValue in 1024..65535

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = when {
                        status.running -> Tr.ui("运行中")
                        status.starting -> Tr.ui("启动中…")
                        else -> Tr.ui("已停止")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = Tr.ui(Tr.f("%s 次请求", status.requests)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = endpoint,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { copyText(context, "API endpoint", endpoint) }) {
                    Text(Tr.ui("复制"))
                }
            }
            Text(
                text = if (config.lan) {
                    Tr.ui("绑定 0.0.0.0：同一 Wi-Fi 的设备可用本机 IP 访问")
                } else {
                    Tr.ui(Tr.f("仅绑定 127.0.0.1：电脑调试请先 adb forward tcp:%s tcp:%s", port, port))
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(10.dp))
            HorizontalDivider()
            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { text ->
                        val digits = text.filter { it.isDigit() }.take(5)
                        portText = digits
                        val value = digits.toIntOrNull()
                        if (value != null && value in 1024..65535) {
                            manager.setPort(value)
                        }
                    },
                    label = { Text(Tr.ui("端口")) },
                    singleLine = true,
                    enabled = !busy,
                    isError = portText.isNotEmpty() && !portValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(132.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(Tr.ui("局域网访问"), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = if (config.lan) Tr.ui("0.0.0.0（需谨慎）") else Tr.ui("127.0.0.1（推荐）"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = config.lan,
                    onCheckedChange = { manager.setLan(it) },
                    enabled = !busy,
                )
            }
            when {
                busy -> Text(
                    text = Tr.ui("运行中不能修改端口 / 绑定地址，请先停止"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )

                portText.isNotEmpty() && !portValid -> Text(
                    text = Tr.ui("端口范围 1024-65535"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (config.port == engineHint.port) {
                Text(
                    text = Tr.ui(Tr.f("中继端口与本机引擎 API 端口相同（%s），启动会被占用；请换一个端口", engineHint.port)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (config.exposed.isEmpty()) {
                Text(
                    text = Tr.ui("还没有勾选模型：/v1/models 会为空，聊天请求返回 503"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (config.activeKeyCount == 0) {
                Text(
                    text = Tr.ui("还没有可用密钥：所有请求会返回 401，请先生成 sk- 密钥"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider()
            Spacer(Modifier.height(4.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(Tr.ui("后台常驻"), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = if (status.foregroundServiceDeclared) {
                            Tr.ui("已注册前台服务，息屏后继续运行")
                        } else {
                            Tr.ui("未注册前台服务：应用内托管，退出应用后停止")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (status.foregroundServiceDeclared) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.tertiary
                        },
                    )
                }
                TextButton(onClick = { openBatterySettings(context) }) {
                    Text(Tr.ui("电池设置"))
                }
            }
            status.warning?.let { warning ->
                Text(
                    text = Tr.ui(warning),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            status.lastError?.let { error ->
                Text(
                    text = Tr.ui(error),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(Modifier.height(8.dp))
            Row {
                MetricItem("已暴露模型", "${config.exposed.size}", Modifier.weight(1f))
                MetricItem("可用密钥", "${config.activeKeyCount}", Modifier.weight(1f))
                MetricItem(
                    "最近调用",
                    if (status.lastRequestAt > 0L) formatTime(status.lastRequestAt) else "—",
                    Modifier.weight(1.2f),
                )
            }
        }
    }
}

// -------------------------------------------------------------------- sources

@Composable
private fun SourceCard(
    manager: ApiManager,
    kind: ApiSourceKind,
    probe: ApiSourceProbe,
    config: ApiRelayConfig,
    onOpenSettings: () -> Unit,
) {
    val isLocal = kind == ApiSourceKind.LOCAL
    val savedUrl = if (isLocal) config.localBaseUrl else config.externalBaseUrl
    var urlText by remember(savedUrl) { mutableStateOf(savedUrl) }
    var keyText by remember(config.externalApiKey) { mutableStateOf(config.externalApiKey) }
    var showKey by remember { mutableStateOf(false) }
    var customId by remember { mutableStateOf("") }
    val exposed = config.exposedFor(kind)
    val engineHint = manager.engineHint

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(
                        if (isLocal) R.drawable.ic_ms_memory else R.drawable.ic_ms_api
                    ),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = kind.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (isLocal) {
                            Tr.ui("复用本机引擎的 /v1 接口")
                        } else {
                            Tr.ui("任意 OpenAI 兼容服务（自动补 /v1）")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (probe.loading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(
                        text = Tr.ui(Tr.f("%s 已选", exposed.size)),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = urlText,
                onValueChange = { urlText = it },
                label = { Text(Tr.ui("接口地址")) },
                placeholder = {
                    Text(if (isLocal) "http://127.0.0.1:4000/v1" else "https://api.openai.com/v1")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!isLocal) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { keyText = it },
                    label = { Text(Tr.ui("服务商 API Key")) },
                    placeholder = { Text("sk-…") },
                    singleLine = true,
                    visualTransformation = if (showKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) Tr.ui("隐藏") else Tr.ui("显示"))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        val saved = if (isLocal) {
                            manager.setLocalBaseUrl(urlText)
                        } else {
                            manager.saveExternal(urlText, keyText)
                        }
                        if (saved) {
                            urlText = if (isLocal) {
                                manager.config.localBaseUrl
                            } else {
                                manager.config.externalBaseUrl
                            }
                            manager.refreshSource(kind)
                        }
                    },
                ) { Text(Tr.ui("保存")) }
                FilledTonalButton(
                    onClick = { manager.refreshSource(kind) },
                    enabled = !probe.loading,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ms_refresh),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (probe.loading) Tr.ui("刷新中…") else Tr.ui("刷新模型"))
                }
                if (isLocal) {
                    TextButton(
                        onClick = {
                            if (manager.syncLocalPort()) {
                                urlText = manager.config.localBaseUrl
                            }
                        },
                    ) { Text(Tr.ui("同步引擎端口")) }
                }
            }

            if (isLocal) {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (engineHint.apiEnabled) {
                                Tr.ui(Tr.f("引擎 API 已开启（端口 %s）", engineHint.port))
                            } else {
                                Tr.ui(Tr.f("设置里未开启 API 服务；加载模型后端口 %s 也可用", engineHint.port))
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onOpenSettings) { Text(Tr.ui("去设置")) }
                }
            }

            if (probe.checkedAt > 0L) {
                Text(
                    text = Tr.ui(Tr.f("上次刷新 %s", formatTime(probe.checkedAt))),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            probe.error?.let { error ->
                Text(
                    text = Tr.ui(error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (probe.models.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = Tr.ui(Tr.f("接口返回 %s 个模型 · 勾选后对外暴露", probe.models.size)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                probe.models.take(200).forEach { info ->
                    val checked = exposed.any { it.id == info.id }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { manager.toggleExposed(kind, info.id, info.id) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = info.id,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (info.ownedBy.isNotBlank()) {
                                Text(
                                    text = info.ownedBy,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (probe.models.size > 200) {
                    Text(
                        text = Tr.ui("仅显示前 200 个模型"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }

            val extra = exposed.filter { model ->
                probe.models.none { it.id == model.id }
            }
            if (extra.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = Tr.ui("手动添加 / 已不在列表中的模型"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                extra.forEach { model ->
                    ExposedRow(
                        model = model,
                        onRemove = { manager.removeExposed(kind, model.id) },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customId,
                    onValueChange = { customId = it },
                    label = { Text(Tr.ui("自定义模型 id")) },
                    placeholder = { Text(Tr.ui("例如 qwen2.5-7b-instruct")) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = {
                        if (manager.addCustomModel(kind, customId)) customId = ""
                    },
                    enabled = customId.isNotBlank(),
                ) { Text(Tr.ui("添加")) }
            }
            if (exposed.isNotEmpty()) {
                TextButton(onClick = { manager.clearExposed(kind) }) {
                    Text(Tr.ui("取消全部暴露"))
                }
            }
        }
    }
}

@Composable
private fun ExposedRow(model: ExposedModel, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onRemove() }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = true, onCheckedChange = null)
        Column(Modifier.weight(1f)) {
            Text(
                text = model.id,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.custom) {
                Text(
                    text = Tr.ui("自定义 id"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                painter = painterResource(R.drawable.ic_ms_delete),
                contentDescription = "移除模型",
                tint = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

// ----------------------------------------------------------------------- keys

@Composable
private fun KeyGeneratorCard(manager: ApiManager) {
    var name by remember { mutableStateOf("") }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = Tr.ui("生成 sk- 密钥"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = Tr.ui("密钥只保存在本机，客户端用 Authorization: Bearer sk-… 访问中继"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(Tr.ui("名称（可选）")) },
                    placeholder = { Text(Tr.ui("例如：笔记本 / 手机 App")) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    manager.generateKey(name)
                    name = ""
                }) { Text(Tr.ui("生成")) }
            }
        }
    }
}

@Composable
private fun KeyCard(manager: ApiManager, key: ApiKeyEntry, context: Context) {
    var reveal by remember(key.id) { mutableStateOf(false) }
    var confirmRevoke by remember(key.id) { mutableStateOf(false) }
    var confirmDelete by remember(key.id) { mutableStateOf(false) }
    val ready = key.status == ApiKeyStatus.READY

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = key.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                KeyStatusChip(key.status)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (reveal) key.secret else key.maskedSecret,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { reveal = !reveal }, enabled = ready) {
                    Text(if (reveal) Tr.ui("隐藏") else Tr.ui("显示"))
                }
                TextButton(
                    onClick = { copyText(context, "API key", key.secret) },
                    enabled = ready,
                ) { Text(Tr.ui("复制")) }
            }
            Text(
                text = buildString {
                    append(Tr.ui(Tr.f("创建于 %s", formatTime(key.createdAt))))
                    if (key.requests > 0) append(Tr.ui(Tr.f(" · %s 次调用", key.requests)))
                    if (key.lastUsedAt > 0L) append(Tr.ui(Tr.f(" · 最近 %s", formatTime(key.lastUsedAt))))
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (key.status) {
                    ApiKeyStatus.GENERATING -> Text(
                        text = Tr.ui("正在生成安全随机密钥…"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )

                    ApiKeyStatus.READY -> TextButton(onClick = { confirmRevoke = true }) {
                        Text(Tr.ui("吊销"))
                    }

                    ApiKeyStatus.REVOKED -> Text(
                        text = Tr.ui("已吊销，中继会立即拒绝此密钥"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { confirmDelete = true }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_ms_delete),
                        contentDescription = "删除密钥",
                        tint = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            if (key.status == ApiKeyStatus.GENERATING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (confirmRevoke) {
        AlertDialog(
            onDismissRequest = { confirmRevoke = false },
            title = { Text(Tr.ui("吊销密钥")) },
            text = { Text(Tr.ui(Tr.f("吊销「%s」后，使用该密钥的客户端会立即收到 401。", key.name))) },
            confirmButton = {
                TextButton(onClick = {
                    manager.revokeKey(key.id)
                    confirmRevoke = false
                }) { Text(Tr.ui("吊销")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRevoke = false }) { Text(Tr.ui("取消")) }
            },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(Tr.ui("删除密钥")) },
            text = { Text(Tr.ui(Tr.f("删除「%s」后无法恢复。", key.name))) },
            confirmButton = {
                TextButton(onClick = {
                    manager.deleteKey(key.id)
                    confirmDelete = false
                }) { Text(Tr.ui("删除")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(Tr.ui("取消")) }
            },
        )
    }
}

@Composable
private fun KeyStatusChip(status: ApiKeyStatus) {
    val (label, container, content) = when (status) {
        ApiKeyStatus.GENERATING -> Triple(
            "生成中",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )

        ApiKeyStatus.READY -> Triple(
            "可用",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )

        ApiKeyStatus.REVOKED -> Triple(
            "已吊销",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.extraSmall) {
        Text(
            text = Tr.ui(label),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

// ---------------------------------------------------------------------- usage

@Composable
private fun UsageCard(config: ApiRelayConfig, status: ApiRelayStatus, context: Context) {
    val port = if (status.running) status.port else config.port
    val endpoint = "http://127.0.0.1:$port/v1"
    val readyKey = config.keys.firstOrNull { it.status == ApiKeyStatus.READY }
    val fullKey = readyKey?.secret ?: "sk-你的密钥"
    val shownKey = readyKey?.maskedSecret ?: "sk-…"
    val model = config.exposed.firstOrNull()?.id ?: "模型id"

    val sampleFull = buildString {
        append("OPENAI_BASE_URL=$endpoint\n")
        append("OPENAI_API_KEY=$fullKey\n")
        append("模型: $model\n\n")
        append("curl $endpoint/chat/completions \\\n")
        append("  -H \"Authorization: Bearer $fullKey\" \\\n")
        append("  -H \"Content-Type: application/json\" \\\n")
        append("  -d '{\"model\":\"$model\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}],\"stream\":true}'\n")
    }
    val sampleShown = buildString {
        append("OPENAI_BASE_URL=$endpoint\n")
        append("OPENAI_API_KEY=$shownKey\n")
        append("模型: $model\n\n")
        append("curl $endpoint/chat/completions \\\n")
        append("  -H \"Authorization: Bearer $shownKey\" \\\n")
        append("  -H \"Content-Type: application/json\" \\\n")
        append("  -d '{\"model\":\"$model\",\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}],\"stream\":true}'\n")
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.large,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "OpenAI SDK / curl",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { copyText(context, "API 接入信息", sampleFull) }) {
                    Text(Tr.ui("复制接入信息"))
                }
            }
            Text(
                text = sampleShown,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = Tr.ui("支持 GET /v1/models、POST /v1/chat/completions（含 SSE 流式）；") +
                    Tr.ui("model 填上面已暴露的 id，中继会按来源转发到本机引擎或外部服务。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// -------------------------------------------------------------------- helpers

private fun copyText(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun openBatterySettings(context: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return
    }
}

private fun formatTime(timestamp: Long): String {
    if (timestamp <= 0L) return "—"
    return runCatching {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))
    }.getOrDefault("—")
}
