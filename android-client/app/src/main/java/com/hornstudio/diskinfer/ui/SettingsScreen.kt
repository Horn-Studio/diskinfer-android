@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.ModelSource
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.engine.EngineSpec
import com.hornstudio.diskinfer.engine.EngineStatus
import com.hornstudio.diskinfer.optional.OptionalBackend
import com.hornstudio.diskinfer.optional.OptionalBackendManager
import com.hornstudio.diskinfer.update.UpdateManager
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: AppSettings,
    models: List<ModelEntry>,
    estimateModel: ModelEntry?,
    engines: List<EngineSpec>,
    engineAbi: String,
    engineStatus: EngineStatus,
    onChange: (AppSettings) -> Unit,
    onSelectEngine: (EngineSpec) -> Unit,
    onSelectEstimateModel: (ModelEntry?) -> Unit,
    onChangeSelectedModel: (String?) -> Unit,
    onImportEngine: () -> Unit,
    onDeleteEngine: (String) -> Unit,
    optionalBackends: List<OptionalBackend> = emptyList(),
    optionalBusy: Boolean = false,
    onImportOptionalBackend: () -> Unit = {},
    onDeleteOptionalBackend: (String) -> Unit = {},
    onOpenUrl: (String) -> Unit,
    onOpenApiManager: () -> Unit = {},
    onClearCache: () -> Unit = {},
    onClearFinetuneRuns: () -> Unit = {},
    remoteBusy: Boolean = false,
    remoteMessage: String = "",
    onMountRemote: (String, String, String) -> Unit = { _, _, _ -> },
    onOpenRemoteWeb: () -> Unit = {},
    remoteFocusToken: Int = 0,
    rootGranted: Boolean = false,
    rootBusy: Boolean = false,
    rootMessage: String = "",
    onRequestRoot: () -> Unit = {},
    componentUpdates: List<UpdateManager.ComponentInfo> = emptyList(),
    componentCheckBusy: Boolean = false,
    componentCheckError: String = "",
    componentChecked: Boolean = false,
    componentInstallBusy: Boolean = false,
    componentInstallKey: String = "",
    componentDownloadState: String = "",
    onCheckComponentUpdates: () -> Unit = {},
    onInstallComponentUpdate: (UpdateManager.ComponentInfo, UpdateManager.ComponentFile) -> Unit =
        { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val engine = engines.firstOrNull { it.id == settings.engineId } ?: engines.firstOrNull()
    val model = estimateModel
    val (resident, peak) = remember(settings, engine, model) {
        estimateRam(engine, model, settings)
    }
    val greedy = settings.greedy
    var moreOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(remoteFocusToken) {
        if (remoteFocusToken > 0) {
            // remote model section is item index 9 (header) in this list
            listState.animateScrollToItem(9)
        }
    }
    // The manifest groups use repo names: an engine with the same id is the
    // installed counterpart, and a backend group name equals the optional
    // backend kind (finetune / creation). Their version is shown next to the
    // latest one so the row can tell "可更新" from "已安装".
    val installedComponentVersion: (UpdateManager.ComponentInfo) -> String = { info ->
        when (info.kind) {
            "backend" -> optionalBackends.firstOrNull { it.kind == info.name }?.version.orEmpty()
            else -> engines.firstOrNull { it.id == info.name }?.version.orEmpty()
        }
    }
    val componentUpdateCount = componentUpdates.count { info ->
        val installed = installedComponentVersion(info)
        installed.isBlank() || installed != info.latest
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionHeader("外观与行为", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_analytics) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(
                        Tr.ui("主题"),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (value, label) ->
                            FilterChip(
                                selected = settings.themeMode == value,
                                onClick = { onChange(settings.copy(themeMode = value)) },
                                label = { Text(Tr.ui(label)) },
                            )
                        }
                    }
                    SwitchRow(
                        title = "动态取色",
                        subtitle = "Android 12+ 跟随系统壁纸配色",
                        checked = settings.dynamicColor,
                        onCheckedChange = { onChange(settings.copy(dynamicColor = it)) },
                    )
                    SwitchRow(
                        title = "保持屏幕常亮",
                        subtitle = "生成/训练时防止自动锁屏",
                        checked = settings.keepScreenOn,
                        onCheckedChange = { onChange(settings.copy(keepScreenOn = it)) },
                    )
                    val context = LocalContext.current
                    var lang by remember { mutableStateOf(Tr.current()) }
                    Text(
                        Tr.ui("界面语言"),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("zh-CN" to "简体中文", "en" to "English", "zh-TW" to "繁體中文").forEach { (value, label) ->
                            FilterChip(
                                selected = lang == value,
                                onClick = {
                                    lang = value
                                    Tr.setLanguage(context, value)
                                },
                                label = { Text(Tr.ui(label)) },
                            )
                        }
                    }
                    Text(
                        Tr.ui("语言包位于 app 私有目录 lang/，可替换 assets/lang/en.json、zh-TW.json。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                }
            }
        }

        item { SectionHeader("引擎", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_memory) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column {
                    val available = engines.filter { it.available }
                    val unavailable = engines.filter { !it.available }
                    var showUnavailable by rememberSaveable { mutableStateOf(false) }
                    available.forEach { spec ->
                        EngineRow(
                            spec = spec,
                            selected = spec.id == engine?.id,
                            onSelect = { onSelectEngine(spec) },
                            onDelete = if (spec.imported) ({ onDeleteEngine(spec.id) }) else null,
                        )
                    }
                    if (unavailable.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showUnavailable = !showUnavailable }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    Tr.ui("其他设备的引擎"),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    Tr.ui(Tr.f("%s 个 · 当前架构不可用，展开后仍可选择", unavailable.size)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                if (showUnavailable) Tr.ui("收起") else Tr.ui("展开"),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                painter = androidx.compose.ui.res.painterResource(
                                    if (showUnavailable) com.hornstudio.diskinfer.R.drawable.ic_ms_keyboard_arrow_up
                                    else com.hornstudio.diskinfer.R.drawable.ic_ms_keyboard_arrow_down
                                ),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        AnimatedVisibility(visible = showUnavailable) {
                            Column {
                                unavailable.forEach { spec ->
                                    EngineRow(
                                        spec = spec,
                                                    selected = spec.id == engine?.id,
                                        onSelect = { onSelectEngine(spec) },
                                        onDelete = if (spec.imported) ({ onDeleteEngine(spec.id) }) else null,
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onImportEngine() }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(Tr.ui("导入引擎包"), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                Tr.ui("zip：engine.json + bin/<架构>/引擎二进制"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            Tr.ui("选择 zip"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !componentCheckBusy && !componentInstallBusy) {
                                onCheckComponentUpdates()
                            }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(Tr.ui("检查组件更新"), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                Tr.ui("从 ModelScope 清单获取引擎与后端的最新版本，下载后按引擎包导入"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (componentCheckBusy) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            if (componentCheckBusy) Tr.ui("检查中…") else Tr.ui("检查"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (componentCheckError.isNotBlank()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        Text(
                            text = componentCheckError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    } else if (componentChecked && componentUpdates.isEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        Text(
                            text = Tr.ui("没有可更新的组件包，当前已是最新。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    }
                    if (componentUpdates.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        Text(
                            text = if (componentUpdateCount > 0) {
                                Tr.ui(Tr.f("发现 %s 个组件包，其中 %s 个可更新", componentUpdates.size, componentUpdateCount))
                            } else {
                                Tr.ui("没有可更新的组件包，仍可重新下载安装")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        )
                        Column(Modifier.padding(bottom = 6.dp)) {
                            componentUpdates.forEach { info ->
                                ComponentUpdateRow(
                                    info = info,
                                    installedVersion = installedComponentVersion(info),
                                    busy = componentInstallBusy &&
                                        componentInstallKey == "${info.kind}:${info.name}",
                                    enabled = !componentCheckBusy && !componentInstallBusy,
                                    onInstall = {
                                        info.files.firstOrNull()?.let { file ->
                                            onInstallComponentUpdate(info, file)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (componentDownloadState.isNotBlank()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        Text(
                            text = componentDownloadState,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (componentDownloadState.contains("失败") || componentDownloadState.contains("Failed", true)) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        item { SectionHeader("可选引擎", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_bolt) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(
                        Tr.ui("微调与画图后端不再内置在安装包里"),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                    )
                    Text(
                        Tr.ui("首次使用需导入对应 zip；导入成功后底部导航才会出现「微调」/「画图」Tab，卸载后 Tab 隐藏。安装包可从 DiscInfer 桌面端或 ModelScope 下载。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    )
                    Spacer(Modifier.height(4.dp))
                    OptionalBackendStatusRow(
                        title = "微调后端",
                        backend = optionalBackends.firstOrNull { it.kind == OptionalBackendManager.KIND_FINETUNE },
                    )
                    OptionalBackendStatusRow(
                        title = "画图后端",
                        backend = optionalBackends.firstOrNull { it.kind == OptionalBackendManager.KIND_CREATION },
                    )
                    if (optionalBackends.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                        Text(
                            Tr.ui("已安装的可选引擎"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        )
                        optionalBackends.forEach { backend ->
                            OptionalBackendRow(
                                backend = backend,
                                busy = optionalBusy,
                                onDelete = { onDeleteOptionalBackend(backend.id) },
                            )
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !optionalBusy) { onImportOptionalBackend() }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (optionalBusy) Tr.ui("正在导入…") else Tr.ui("导入可选引擎（zip）"),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                Tr.ui("zip：engine.json（kind=finetune / creation）+ 引擎文件"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            if (optionalBusy) Tr.ui("请稍候") else Tr.ui("选择 zip"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item { SectionHeader("模型下载", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_search) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(Tr.ui("模型源"), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        Tr.ui("决定「搜索模型」默认显示的推荐榜和搜索来源"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModelSource.entries.forEach { s ->
                            FilterChip(
                                selected = ModelSource.from(settings.modelSource) == s,
                                onClick = { onChange(settings.copy(modelSource = s.key)) },
                                label = { Text(s.label) },
                            )
                        }
                    }
                }
            }
        }

        item { SectionHeader("远程模型（网盘）", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_storage) }
        item {
            var remoteUrl by remember { mutableStateOf("") }
            var remoteUser by remember { mutableStateOf("") }
            var remotePass by remember { mutableStateOf("") }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text(
                        Tr.ui("挂载 HTTP / WebDAV 远程分片模型"),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        Tr.ui("填 manifest.json 地址；本地只存 header，其余按 Range 拉取。Cloudreve/WebDAV 可同时填账号密码。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        label = { Text(Tr.ui("manifest.json 地址")) },
                        singleLine = true,
                        placeholder = { Text("http://192.168.1.16:19081/manifest.json") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = remoteUser,
                        onValueChange = { remoteUser = it },
                        label = { Text(Tr.ui("用户名（可选）")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = remotePass,
                        onValueChange = { remotePass = it },
                        label = { Text(Tr.ui("密码 / Token（可选）")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { onMountRemote(remoteUrl.trim(), remoteUser, remotePass) },
                            enabled = !remoteBusy && remoteUrl.isNotBlank(),
                        ) {
                            if (remoteBusy) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(if (remoteBusy) Tr.ui("挂载中…") else Tr.ui("挂载模型"))
                        }
                        OutlinedButton(onClick = onOpenRemoteWeb, enabled = !remoteBusy) {
                            Text(Tr.ui("网页抓直链"))
                        }
                        Text(
                            Tr.ui("直链 / WebDAV / 网盘页面"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (remoteMessage.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            remoteMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        item { SectionHeader("高级性能（root）", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_memory) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text(Tr.ui("root 权限"), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (rootGranted) {
                            Tr.ui("已授权：内存池上限提高到 8192 MiB；启动引擎时会尝试设置 OOM 保护和更高优先级。")
                        } else {
                            Tr.ui("可选。授权后可以把内存池调到超过 2048 MiB，并降低推理引擎被系统回收的概率；不授权不影响普通使用。")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = onRequestRoot, enabled = !rootBusy && !rootGranted) {
                            if (rootBusy) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(if (rootGranted) Tr.ui("root 已授权") else if (rootBusy) Tr.ui("请求中…") else Tr.ui("请求 root 权限"))
                        }
                        Text(
                            if (rootGranted) Tr.ui("Arena 上限 8192 MiB") else Tr.ui("Arena 上限 2048 MiB"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (rootMessage.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(rootMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item { SectionHeader("推理参数", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_tune) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    SliderRow(
                        title = "上下文长度",
                        valueText = "${settings.contextLength} tok",
                        value = settings.contextLength.toFloat(),
                        range = 16f..8192f,
                        onValueChange = {
                            val v = ((it / 16f).roundToInt() * 16).coerceAtLeast(16)
                            onChange(settings.copy(contextLength = v))
                        },
                    )
                    SliderRow(
                        title = "最大生成 token",
                        valueText = "${settings.maxTokens}",
                        value = settings.maxTokens.toFloat(),
                        range = 32f..4096f,
                        onValueChange = {
                            val v = ((it / 16f).roundToInt() * 16).coerceAtLeast(32)
                            onChange(settings.copy(maxTokens = v))
                        },
                    )
                    SliderRow(
                        title = "Prefill 批量",
                        valueText = "${settings.prefillBatch} token/批",
                        value = settings.prefillBatch.toFloat(),
                        range = 1f..64f,
                        onValueChange = { onChange(settings.copy(prefillBatch = it.roundToInt().coerceAtLeast(1))) },
                    )
                    SwitchRow(
                        title = "使用聊天模板",
                        subtitle = "关闭后按 role: content 拼接（CPU 引擎走 /completion）",
                        checked = settings.useChatTemplate,
                        onCheckedChange = { onChange(settings.copy(useChatTemplate = it)) },
                    )

                    HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(Tr.ui("推理方式"), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (greedy) Tr.ui("贪心解码：关闭温度/采样参数") else Tr.ui("默认采样"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row {
                            RadioButton(
                                selected = !greedy,
                                onClick = { onChange(settings.copy(greedy = false)) },
                            )
                            Text(
                                Tr.ui("默认"),
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .clickable { onChange(settings.copy(greedy = false)) },
                            )
                            Spacer(Modifier.width(8.dp))
                            RadioButton(
                                selected = greedy,
                                onClick = { onChange(settings.copy(greedy = true)) },
                            )
                            Text(
                                Tr.ui("贪心"),
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .clickable { onChange(settings.copy(greedy = true)) },
                            )
                        }
                    }
                    SliderRow(
                        title = "温度",
                        valueText = String.format("%.2f", settings.temperature),
                        value = settings.temperature,
                        range = 0f..2f,
                        enabled = !greedy,
                        onValueChange = { onChange(settings.copy(temperature = it)) },
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { moreOpen = !moreOpen }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = Tr.ui("更多参数"),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            if (moreOpen) Tr.ui("收起") else Tr.ui("展开"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = if (moreOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (moreOpen) {
                        SliderRow(
                            title = "Top-K",
                            valueText = "${settings.topK}",
                            value = settings.topK.toFloat(),
                            range = 1f..200f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(topK = it.roundToInt().coerceAtLeast(1))) },
                        )
                        SliderRow(
                            title = "Top-P",
                            valueText = String.format("%.2f", settings.topP),
                            value = settings.topP,
                            range = 0f..1f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(topP = it)) },
                        )
                        SliderRow(
                            title = "重复惩罚",
                            valueText = String.format("%.2f", settings.repeatPenalty),
                            value = settings.repeatPenalty,
                            range = 1.0f..2.0f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(repeatPenalty = it)) },
                        )
                        SliderRow(
                            title = "重复惩罚窗口",
                            valueText = "${settings.repeatLastN} token",
                            value = settings.repeatLastN.toFloat(),
                            range = 0f..512f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(repeatLastN = it.roundToInt())) },
                        )
                        SliderRow(
                            title = "存在惩罚",
                            valueText = String.format("%+.2f", settings.presencePenalty),
                            value = settings.presencePenalty,
                            range = -2f..2f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(presencePenalty = it)) },
                        )
                        SliderRow(
                            title = "频率惩罚",
                            valueText = String.format("%+.2f", settings.frequencyPenalty),
                            value = settings.frequencyPenalty,
                            range = -2f..2f,
                            enabled = !greedy,
                            onValueChange = { onChange(settings.copy(frequencyPenalty = it)) },
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(Tr.ui("随机种子"), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    Tr.ui("-1 = 每次随机"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            OutlinedTextField(
                                value = settings.seed.toString(),
                                onValueChange = { text ->
                                    val v = text.filter { it.isDigit() || it == '-' }.take(10).toIntOrNull()
                                    if (v != null) onChange(settings.copy(seed = v))
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.width(120.dp),
                            )
                        }
                        SliderRow(
                            title = "线程数",
                            valueText = "${settings.threads}",
                            value = settings.threads.toFloat(),
                            range = 1f..16f,
                            onValueChange = { onChange(settings.copy(threads = it.roundToInt().coerceAtLeast(1))) },
                        )
                    }
                }
            }
        }

        item { SectionHeader("磁盘流式（仅 diskinfer）", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_storage) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    val arenaEnabled = engine?.supportsArena ?: true
                    SwitchRow(
                        title = "内存池自动",
                        subtitle = if (!arenaEnabled) "llama.cpp CPU 不使用磁盘 arena" else if (rootGranted) "自动 = 物理内存 / 8（root 上限 8192 MiB）" else "自动 = 物理内存 / 8（176..2048 MiB）",
                        checked = settings.arenaAuto,
                        enabled = arenaEnabled,
                        onCheckedChange = { onChange(settings.copy(arenaAuto = it)) },
                    )
                    SliderRow(
                        title = "内存池 (MiB)",
                        valueText = if (settings.arenaAuto) "自动" else "${settings.arenaMiB} MiB",
                        value = settings.arenaMiB.toFloat(),
                        range = (if (engine?.imported == false) 4f else 8f)..(if (rootGranted) 8192f else 2048f),
                        enabled = arenaEnabled && !settings.arenaAuto,
                        onValueChange = { onChange(settings.copy(arenaMiB = it.roundToInt().coerceAtLeast(if (engine?.imported == false) 4 else 8))) },
                    )
                    if (arenaEnabled && !settings.arenaAuto && settings.arenaMiB < 8) {
                        Text(Tr.ui("极小内存池适合小模型，大张量模型可能自动提高至 8 MiB。若推理失败，请调高内存池。"), style = MaterialTheme.typography.bodySmall)
                    }
                    SwitchRow(
                        title = "MoE 快速路径",
                        subtitle = if (!arenaEnabled) "llama.cpp CPU 不支持" else "只读激活的专家，适合 MoE 模型",
                        checked = settings.moe,
                        enabled = arenaEnabled,
                        onCheckedChange = { onChange(settings.copy(moe = it)) },
                    )
                    SwitchRow(
                        title = "读盘缓存",
                        subtitle = if (!arenaEnabled) {
                            "llama.cpp CPU 不使用磁盘 arena"
                        } else if (settings.diskCache) {
                            "开启：用系统 page cache，减少 flash 磨损"
                        } else {
                            "关闭：O_DIRECT 直读，压低内存占用"
                        },
                        checked = settings.diskCache,
                        enabled = arenaEnabled,
                        onCheckedChange = { onChange(settings.copy(diskCache = it)) },
                    )
                }
            }
        }

        item { SectionHeader("API 服务", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_api) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column {
                    SwitchRow(
                        title = "开启 API 服务",
                        subtitle = "OpenAI 兼容 /v1（无鉴权）",
                        checked = settings.apiEnabled,
                        onCheckedChange = { onChange(settings.copy(apiEnabled = it)) },
                    )
                    if (settings.apiEnabled) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                        SwitchRow(
                            title = "局域网访问",
                            subtitle = if (settings.apiLan) "绑定 0.0.0.0，同网段可访问" else "只绑定 127.0.0.1（adb forward 使用）",
                            checked = settings.apiLan,
                            onCheckedChange = { onChange(settings.copy(apiLan = it)) },
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = Tr.ui("端口"),
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = settings.apiPort.toString(),
                                onValueChange = { text ->
                                    val port = text.filter { it.isDigit() }.take(5).toIntOrNull()
                                    if (port != null && port in 1024..65535) {
                                        onChange(settings.copy(apiPort = port))
                                    }
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.width(130.dp),
                            )
                        }
                        InfoRow(
                            "地址",
                            "http://${if (settings.apiLan) "0.0.0.0" else "127.0.0.1"}:${settings.apiPort}/v1",
                            valueColor = if (engineStatus.phase == com.hornstudio.diskinfer.engine.EnginePhase.READY) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                null
                            },
                        )
                        InfoRow(
                            "状态",
                            when (engineStatus.phase) {
                                com.hornstudio.diskinfer.engine.EnginePhase.READY -> "运行中（端口 ${engineStatus.port}）"
                                com.hornstudio.diskinfer.engine.EnginePhase.STARTING -> "启动中…"
                                com.hornstudio.diskinfer.engine.EnginePhase.ERROR -> "启动失败"
                                else -> "未启动"
                            },
                        )
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenApiManager() }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = androidx.compose.ui.res.painterResource(com.hornstudio.diskinfer.R.drawable.ic_ms_api),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(Tr.ui("API 管理器"), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            Tr.ui("本机模型 / 外部 API / sk 密钥 / 端口与中转服务"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(Tr.ui("打开"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        item { SectionHeader("内存预估", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_analytics) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(20.dp)) {
                    var expanded by remember { mutableStateOf(false) }
                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = it },
                    ) {
                        OutlinedTextField(
                            value = model?.displayName ?: if (models.isEmpty()) "还没有模型" else "选择模型",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(Tr.ui("按模型预估")) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                            modifier = Modifier
                                .menuAnchor(androidx.compose.material3.MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth(),
                        )
                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                        ) {
                            models.forEach { m ->
                                DropdownMenuItem(
                                    text = { Text("${m.displayName} · ${m.arch}") },
                                    onClick = {
                                        onSelectEstimateModel(m)
                                        onChangeSelectedModel(m.id)
                                        expanded = false
                                    },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.Bottom) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                Tr.ui("常驻"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                formatMiB(resident),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                Tr.ui("峰值"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                formatMiB(peak),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (engine?.supportsArena == false) {
                            Tr.ui("llama.cpp CPU：整模型进内存（近似值，含 KV / 计算缓冲）")
                        } else {
                            Tr.ui("diskinfer：元数据 + KV + arena（近似值，真实值以引擎 --mem-probe 为准）")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { SectionHeader("系统提示词", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_text_fields) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                OutlinedTextField(
                    value = settings.systemPrompt,
                    onValueChange = { onChange(settings.copy(systemPrompt = it)) },
                    placeholder = { Text(Tr.ui("默认无。例如：你是一个简洁的助手。")) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                )
            }
        }

        item { SectionHeader("对话字号", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_format_size) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                SliderRow(
                    title = "字号",
                    valueText = "${settings.chatFontSp} sp",
                    value = settings.chatFontSp.toFloat(),
                    range = 12f..24f,
                    onValueChange = { onChange(settings.copy(chatFontSp = it.roundToInt())) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        item { SectionHeader("存储", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_storage) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(vertical = 12.dp)) {
                    InfoRow("模型与会话", "保存在 App 私有目录，不会被缓存清理删除")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onClearCache) { Text(Tr.ui("清理缓存")) }
                        OutlinedButton(onClick = onClearFinetuneRuns) { Text(Tr.ui("清理微调日志")) }
                    }
                }
            }
        }

        item { SectionHeader("关于", modifier = Modifier.padding(horizontal = 4.dp), iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_info) }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.large,
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(vertical = 8.dp)) {
                    InfoRow("应用", "diskinfer ${com.hornstudio.diskinfer.APP_VERSION}")
                    InfoRow("开发者", "Horn.Studio")
                    InfoRow("引擎", engine?.label() ?: "—")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl("https://github.com/Horn-Studio/diskinfer-android") }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            Tr.ui("开源地址"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "github.com/Horn-Studio/diskinfer-android",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                    InfoRow("图形引擎", "local-dream · Attribution-NonCommercial 4.0")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl("https://github.com/xororz/local-dream") }
                            .padding(horizontal = 20.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("local-dream", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text("xororz", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    InfoRow("训练引擎", "qvac-fabric-llm-finetune · MIT")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl("https://github.com/tether-ai-research/qvac-fabric-llm-finetune") }
                            .padding(horizontal = 20.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("qvac-fabric-llm-finetune", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text("tether-ai-research", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                    InfoRow("网盘脚本", "网盘直链下载助手 6.2.7 · AGPL-3.0")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrl("https://github.com/syhyz1990/baiduyun") }
                            .padding(horizontal = 20.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(Tr.ui("panlinker.user.js · WebView 移植"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text("YouXiaoHou", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineRow(
    spec: EngineSpec,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = spec.label(),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!spec.available) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        Tr.ui("不可用"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            Text(
                text = buildString {
                    if (spec.imported) append(Tr.ui("导入引擎 · "))
                    append(Tr.ui(Tr.f("架构 %s", spec.abi)))
                    if (!spec.available) append(Tr.ui(" · 当前设备没有该架构二进制"))
                    if (spec.available && !spec.supportsArena) append(Tr.ui(" · 原生 mmap"))
                    if (spec.available && spec.supportsArena) append(Tr.ui(" · 磁盘流式"))
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "删除导入引擎",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ComponentUpdateRow(
    info: UpdateManager.ComponentInfo,
    installedVersion: String,
    busy: Boolean,
    enabled: Boolean,
    onInstall: () -> Unit,
) {
    val file = info.files.firstOrNull()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "${if (info.kind == "engine") Tr.ui("引擎") else Tr.ui("后端")} · ${info.name}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = buildString {
                    append(Tr.ui("最新版本"))
                    append(" ")
                    append(info.latest.ifBlank { "?" })
                    if (file != null) {
                        append(" · ABI ")
                        append(file.abi.ifBlank { Tr.ui("通用") })
                    }
                    if (installedVersion.isNotBlank()) {
                        append(" · ")
                        append(Tr.ui("已装"))
                        append(" ")
                        append(installedVersion)
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        Button(onClick = onInstall, enabled = enabled && file != null) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
            }
            Text(if (busy) Tr.ui("安装中…") else Tr.ui("下载并安装"))
        }
    }
}

@Composable
private fun OptionalBackendStatusRow(
    title: String,
    backend: OptionalBackend?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = Tr.ui(title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (backend != null) {
                Tr.ui(Tr.f("已安装 v%s", backend.version))
            } else {
                Tr.ui("未安装（导入 zip 后可用）")
            },
            style = MaterialTheme.typography.labelMedium,
            color = if (backend != null) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
private fun OptionalBackendRow(
    backend: OptionalBackend,
    busy: Boolean,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "${backend.name} v${backend.version}",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = buildString {
                    append(Tr.ui(backend.kindLabel))
                    if (backend.abi.isNotBlank()) append(" · ${backend.abi}")
                    if (backend.description.isNotBlank()) append(" · ${backend.description}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onDelete, enabled = !busy) {
            Icon(
                Icons.Filled.Delete,
                contentDescription = "卸载可选引擎",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SliderRow(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Column(modifier.padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            enabled = enabled,
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = Tr.ui(title),
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
            )
            Text(
                text = Tr.ui(subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

fun estimateRam(engine: EngineSpec?, model: ModelEntry?, settings: AppSettings): Pair<Double, Double> {
    if (model == null) return 0.0 to 0.0
    val modelMiB = model.sizeBytes / 1024.0 / 1024.0
    val kv = 3.0 + settings.contextLength * 0.12
    val recurrent = if (model.arch.contains("moe", true) || model.displayName.contains("MoE", true)) 19.3 else 0.0
    val compute = 4.0 + settings.prefillBatch * 1.4 + settings.contextLength * 0.003
    return if (engine?.supportsArena == false) {
        val resident = modelMiB + 80.0 + kv + recurrent
        resident to (resident + compute + 64.0)
    } else {
        val meta = (modelMiB * 0.13).coerceIn(24.0, 200.0)
        val arenaUsed = if (settings.arenaAuto) {
            modelMiB.coerceAtMost(1024.0)
        } else {
            settings.arenaMiB.toDouble().coerceAtMost(modelMiB)
        }
        val resident = meta + kv + recurrent + arenaUsed
        resident to (resident + compute + 3.0)
    }
}

fun formatMiB(mib: Double): String {
    return if (mib >= 1024.0) {
        String.format("%.2f GiB", mib / 1024.0)
    } else {
        String.format("%.0f MiB", mib)
    }
}

fun formatModelsCount(models: List<ModelEntry>): String = ModelsRepository.formatSize(models.sumOf { it.sizeBytes }.toLong())
