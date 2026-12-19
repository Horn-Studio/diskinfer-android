/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). The parameter set (prompt / negative / steps / CFG / size /
 * seed / scheduler) mirrors Local Dream's ModelRunScreen.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hornstudio.diskinfer.R
import com.hornstudio.diskinfer.creation.CreationBackendType
import com.hornstudio.diskinfer.creation.CreationCatalog
import com.hornstudio.diskinfer.creation.CreationDevice
import com.hornstudio.diskinfer.creation.CreationEngine
import com.hornstudio.diskinfer.creation.CreationEngineStatus
import com.hornstudio.diskinfer.creation.CreationFilter
import com.hornstudio.diskinfer.creation.CreationFormat
import com.hornstudio.diskinfer.creation.CreationImages
import com.hornstudio.diskinfer.creation.CreationModelSpec
import com.hornstudio.diskinfer.creation.CreationRemoteFile
import com.hornstudio.diskinfer.creation.CreationRemoteRepo
import com.hornstudio.diskinfer.creation.CreationSchedulers
import com.hornstudio.diskinfer.creation.CreationTaskUi
import com.hornstudio.diskinfer.creation.CreationViewModel
import com.hornstudio.diskinfer.creation.InstalledCreationModel
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Public entry point for the Creation section. Self-contained: it owns its
 * ViewModel, model library and engine facade, and does not touch
 * AppViewModel or any other screen.
 */
@Composable
fun CreationScreen(modifier: Modifier = Modifier) {
    val vm: CreationViewModel = viewModel()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showLibrary by rememberSaveable { mutableStateOf(false) }
    var libraryTab by rememberSaveable { mutableIntStateOf(0) }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var showBuildSteps by rememberSaveable { mutableStateOf(false) }
    var showImport by rememberSaveable { mutableStateOf(false) }
    var pendingImportType by remember { mutableStateOf<CreationBackendType?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            vm.importZip(uri, pendingImportType)
            showImport = false
        }
    }
    val savePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            vm.saveResult()
        } else {
            vm.reportError("没有存储权限，无法保存到公共相册")
        }
    }

    LaunchedEffect(vm.notice) {
        val message = vm.notice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        vm.clearNotice()
    }

    BackHandler(enabled = showLibrary) { showLibrary = false }

    Box(modifier = modifier.fillMaxSize()) {
        if (showLibrary) {
            CreationLibrary(
                vm = vm,
                initialTab = libraryTab,
                onBack = { showLibrary = false },
                onUseModel = { id ->
                    vm.selectModel(id)
                    showLibrary = false
                },
                onImport = { showImport = true },
                onShowLicense = { showLicense = true },
            )
        } else {
            CreationStudio(
                vm = vm,
                onOpenLibrary = { libraryTab = 0; showLibrary = true },
                onAddModel = { libraryTab = 2; showLibrary = true },
                onSearchModels = { libraryTab = 1; showLibrary = true },
                onImport = { showImport = true },
                onShowBuildSteps = { showBuildSteps = true },
                onShowLicense = { showLicense = true },
                onSave = {
                    if (CreationImages.needsLegacyPermission() &&
                        !CreationImages.hasLegacyPermission(context)
                    ) {
                        savePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    } else {
                        vm.saveResult()
                    }
                },
            )
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(12.dp),
        )
    }

    if (showBuildSteps) {
        BuildStepsDialog(onDismiss = { showBuildSteps = false })
    }
    if (showLicense) {
        LicenseDialog(onDismiss = { showLicense = false })
    }
    if (showImport) {
        ImportDialog(
            vm = vm,
            onDismiss = { showImport = false },
            onPickLocal = { type ->
                pendingImportType = type
                importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            },
            onImportZip = { file, type ->
                vm.importDownloadedZip(file, type)
                showImport = false
            },
        )
    }
    vm.error?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.clearError() },
            confirmButton = {
                TextButton(onClick = { vm.clearError() }) { Text(Tr.ui("知道了")) }
            },
            title = { Text(Tr.ui("提示")) },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(Tr.ui(message))
                }
            },
        )
    }
}

// ------------------------------------------------------------------ studio

@Composable
private fun CreationStudio(
    vm: CreationViewModel,
    onOpenLibrary: () -> Unit,
    onAddModel: () -> Unit,
    onSearchModels: () -> Unit,
    onImport: () -> Unit,
    onShowBuildSteps: () -> Unit,
    onShowLicense: () -> Unit,
    onSave: () -> Unit,
) {
    if (!vm.modelLoaded) {
        ModelLoadScreen(
            vm = vm,
            onOpenLibrary = onOpenLibrary,
            onAddModel = onAddModel,
            onSearchModels = onSearchModels,
            onImport = onImport,
            onShowBuildSteps = onShowBuildSteps,
            onShowLicense = onShowLicense,
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            StudioHeader(
                onOpenLibrary = onOpenLibrary,
                onImport = onImport,
            )
        }
        item {
            LoadedModelCard(
                model = vm.selectedModel,
                onUnload = { vm.unloadModel() },
            )
        }
        if (vm.importBusy || vm.downloadBusy) {
            item { BackgroundTaskBanner(vm) }
        }
        item { PromptCard(vm) }
        item { ParamsCard(vm) }
        item { GenerateCard(vm) }
        if (vm.result != null || vm.busy) {
            item { GenerationStatusCard(vm, onSave = onSave) }
        }
        item {
            TextButton(onClick = onShowLicense) {
                Text(
                    Tr.ui("模型与代码来源：Local Dream（CC BY-NC 4.0，仅限非商业使用）"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ModelLoadScreen(
    vm: CreationViewModel,
    onOpenLibrary: () -> Unit,
    onAddModel: () -> Unit,
    onSearchModels: () -> Unit,
    onImport: () -> Unit,
    onShowBuildSteps: () -> Unit,
    onShowLicense: () -> Unit,
) {
    val model = vm.selectedModel
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StudioHeader(onOpenLibrary = onOpenLibrary, onImport = onImport) }
        item {
            EngineBanner(
                status = vm.engineStatus,
                checking = vm.engineChecking,
                onShowSteps = onShowBuildSteps,
                onRefresh = { vm.refreshEngine() },
                onRelease = { vm.releaseEngine() },
            )
        }
        item {
            ModelSelectorCard(
                model = model,
                onOpenLibrary = onOpenLibrary,
                onAddModel = onAddModel,
                onSearchModels = onSearchModels,
            )
        }
        item {
            Button(
                onClick = { vm.loadSelectedModel() },
                enabled = !vm.loadingModel && !vm.busy && model != null &&
                    !vm.engineChecking && vm.engineStatus.ready,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (vm.loadingModel) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(Tr.ui("正在加载模型…"))
                } else {
                    Text(Tr.ui("加载模型"))
                }
            }
            if (model == null) {
                Text(
                    Tr.ui("先添加/选择一个模型；加载完成后再进入提示词与生成界面。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!vm.engineChecking && !vm.engineStatus.ready) {
                Text(
                    Tr.ui("原生引擎未就绪，修复上方提示后再加载。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(
                    Tr.ui("加载会把模型常驻到本地引擎；完成后自动进入生成界面。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            TextButton(onClick = onShowLicense) {
                Text(
                    Tr.ui("模型与代码来源：Local Dream（CC BY-NC 4.0，仅限非商业使用）"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LoadedModelCard(model: InstalledCreationModel?, onUnload: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            InitialBadge(model?.name ?: "M")
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    model?.name ?: Tr.ui("模型已加载"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    Tr.ui(Tr.f("已加载 · %s", model?.backend?.label ?: Tr.t("本地引擎"))),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            TextButton(onClick = onUnload) { Text(Tr.ui("更换模型")) }
        }
    }
}

@Composable
private fun StudioHeader(onOpenLibrary: () -> Unit, onImport: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = Tr.ui("创造"),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = Tr.ui("本地 Stable Diffusion · 无需联网 · 由 Local Dream 引擎驱动"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onOpenLibrary) {
            Icon(painterResource(R.drawable.ic_ms_database), contentDescription = "创造模型库")
        }
        IconButton(onClick = onImport) {
            Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "导入模型")
        }
    }
}

@Composable
private fun EngineBanner(
    status: CreationEngineStatus,
    checking: Boolean,
    onShowSteps: () -> Unit,
    onRefresh: () -> Unit,
    onRelease: () -> Unit,
) {
    val ready = status.ready && !checking
    val container = if (ready) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = container),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(R.drawable.ic_ms_bolt),
                    contentDescription = null,
                    tint = if (ready) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (checking) {
                            Tr.ui("正在检查创造引擎…")
                        } else if (ready) {
                            Tr.ui("创造引擎就绪")
                        } else {
                            Tr.ui("创造引擎未就绪")
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (ready) {
                            Tr.ui(Tr.f("模型: %s · 端口 %s", status.serverModelId ?: Tr.t("未加载"), CreationEngine.PORT)) +
                                if (status.serverRunning) Tr.ui(" · 运行中") else ""
                        } else {
                            Tr.ui("原生库尚未打包，生成按钮保持禁用，不会伪造结果。")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (ready) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        },
                    )
                }
                if (checking) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
            if (!ready && !checking) {
                Spacer(Modifier.height(8.dp))
                status.blockingReasons.take(3).forEach { reason ->
                    Text(
                        text = "• $reason",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                if (status.modelMissingFiles.isNotEmpty()) {
                    Text(
                        text = Tr.ui("• 缺少模型文件：") + status.modelMissingFiles.joinToString("、"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row {
                    TextButton(onClick = onShowSteps) { Text(Tr.ui("查看构建步骤")) }
                    TextButton(onClick = onRefresh) { Text(Tr.ui("重新检查")) }
                }
            }
            if (ready && status.serverRunning) {
                Row {
                    TextButton(onClick = onRelease) { Text(Tr.ui("释放引擎内存")) }
                }
            }
        }
    }
}

@Composable
private fun ModelSelectorCard(
    model: InstalledCreationModel?,
    onOpenLibrary: () -> Unit,
    onAddModel: () -> Unit,
    onSearchModels: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenLibrary),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                InitialBadge(model?.name ?: "M")
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = model?.name ?: Tr.ui("还没有创造模型"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (model == null) {
                            Tr.ui("从内置榜添加，或搜索在线仓库 / 导入本地 zip")
                        } else {
                            "${model.backend.label} · ${CreationFormat.bytes(model.sizeBytes)}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onOpenLibrary) { Text(if (model == null) Tr.ui("选择") else Tr.ui("更换")) }
            }
            if (model == null) {
                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onAddModel) { Text(Tr.ui("添加模型")) }
                    TextButton(onClick = onSearchModels) { Text(Tr.ui("搜索模型")) }
                }
            }
        }
    }
}

@Composable
private fun BackgroundTaskBanner(vm: CreationViewModel) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            if (vm.importBusy) {
                Text(
                    Tr.ui("正在导入模型"),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    vm.importProgress ?: Tr.ui("准备中…"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val task = vm.downloadTask
                Text(
                    Tr.ui(Tr.f("正在下载 %s", task?.title ?: "")),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                val fraction = if ((task?.totalBytes ?: 0L) > 0L) {
                    ((task?.doneBytes ?: 0L).toFloat() / (task?.totalBytes ?: 1L))
                        .coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    text = Tr.ui(Tr.f("%s · %s", task?.state ?: Tr.t("下载中"), CreationFormat.bytes(task?.doneBytes ?: 0L))) +
                        if ((task?.totalBytes ?: 0L) > 0L) {
                            " / ${CreationFormat.bytes(task?.totalBytes ?: 0L)}"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = { vm.cancelDownload() }) { Text(Tr.ui("取消下载")) }
                }
            }
        }
    }
}

@Composable
private fun PromptCard(vm: CreationViewModel) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            SectionTitle("提示词", "Prompt")
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = vm.params.prompt,
                onValueChange = { value -> vm.updateParams { it.copy(prompt = value) } },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(Tr.ui("描述你想生成的画面…")) },
                minLines = 3,
                maxLines = 6,
                enabled = !vm.busy,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = vm.params.negativePrompt,
                onValueChange = { value -> vm.updateParams { it.copy(negativePrompt = value) } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(Tr.ui("反向提示词（可选）")) },
                placeholder = { Text("lowres, blurry…") },
                minLines = 2,
                maxLines = 4,
                enabled = !vm.busy,
            )
        }
    }
}

@Composable
private fun ParamsCard(vm: CreationViewModel) {
    val params = vm.params
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            SectionTitle("参数", "仅对当前模型生效")
            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Tr.ui("步数"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                Text(
                    "${params.steps}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Slider(
                value = params.steps.toFloat(),
                onValueChange = { value -> vm.updateParams { it.copy(steps = value.roundToInt()) } },
                valueRange = 1f..50f,
                enabled = !vm.busy,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CFG", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                Text(
                    String.format(Locale.US, "%.1f", params.cfg),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Slider(
                value = params.cfg,
                onValueChange = { value -> vm.updateParams { it.copy(cfg = value) } },
                valueRange = 1f..30f,
                enabled = !vm.busy,
            )

            SchedulerDropdown(
                selected = params.scheduler,
                enabled = !vm.busy,
                onSelect = { id -> vm.updateParams { it.copy(scheduler = id) } },
            )
            if (vm.selectedModel?.backend?.mnn == true) {
                Spacer(Modifier.height(10.dp))
                Text(Tr.ui("计算后端"), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip(
                        label = "CPU",
                        selected = !params.useOpenCl,
                        enabled = !vm.busy,
                        onClick = { vm.updateParams { it.copy(useOpenCl = false) } },
                    )
                    ChoiceChip(
                        label = "GPU (OpenCL)",
                        selected = params.useOpenCl,
                        enabled = !vm.busy,
                        onClick = { vm.updateParams { it.copy(useOpenCl = true) } },
                    )
                }
                Text(
                    Tr.ui("GPU 走 MNN OpenCL；部分 Adreno/Mali 驱动可用，失败时切回 CPU。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))

            Text(Tr.ui("尺寸"), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                vm.sizeOptions.forEach { size ->
                    ChoiceChip(
                        label = "${size}×${size}",
                        selected = params.width == size,
                        enabled = !vm.busy,
                        onClick = { vm.setSize(size) },
                    )
                }
            }
            Text(
                text = Tr.ui("SDXL 固定 1024；SD1.5 仅 512，除非模型目录带 patch；DiT 支持 512–2048。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = if (params.seed < 0L) "" else params.seed.toString(),
                    onValueChange = { text ->
                        val digits = text.filter { it.isDigit() }.take(10)
                        vm.updateParams {
                            it.copy(seed = if (digits.isBlank()) -1L else digits.toLongOrNull() ?: -1L)
                        }
                    },
                    modifier = Modifier.weight(1f),
                    label = { Text(Tr.ui("种子（留空 = 随机）")) },
                    singleLine = true,
                    enabled = !vm.busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { vm.randomizeSeed() },
                    enabled = !vm.busy,
                ) { Text(Tr.ui("随机")) }
            }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = { vm.resetParamsToDefaults() }, enabled = !vm.busy) {
                    Text(Tr.ui("恢复模型默认参数"))
                }
            }
        }
    }
}

@Composable
private fun SchedulerDropdown(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(Tr.ui("采样器"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
                Text(CreationSchedulers.label(selected))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                CreationSchedulers.ALL.forEach { id ->
                    DropdownMenuItem(
                        text = { Text(CreationSchedulers.label(id)) },
                        onClick = {
                            onSelect(id)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GenerateCard(vm: CreationViewModel) {
    val status = vm.engineStatus
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { vm.generate() },
                enabled = vm.canGenerate,
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp),
            ) {
                Icon(painterResource(R.drawable.ic_ms_image), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (vm.busy) Tr.ui("生成中…") else Tr.ui("生成图片"))
            }
            if (vm.busy) {
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { vm.cancelGeneration() },
                    modifier = Modifier.height(50.dp),
                ) { Text(Tr.ui("停止")) }
            }
        }
        if (!status.ready && !vm.engineChecking) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = Tr.ui("引擎未就绪，生成已禁用。点上方「查看构建步骤」查看剩余工作。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (vm.selectedModel == null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = Tr.ui("请先在模型库安装并选择一个模型。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (vm.params.prompt.isBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = Tr.ui("请输入提示词后生成。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GenerationStatusCard(vm: CreationViewModel, onSave: () -> Unit) {
    val result = vm.result
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            if (vm.busy) {
                SectionTitle("正在生成", "${CreationFormat.duration(vm.progress?.elapsedMs ?: 0L)}")
                Spacer(Modifier.height(8.dp))
                val progress = vm.progress
                LinearProgressIndicator(
                    progress = { progress?.fraction ?: 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (progress != null && progress.totalSteps > 0) {
                        Tr.ui(Tr.f("第 %s/%s 步 · ", progress.step.coerceAtMost(progress.totalSteps), progress.totalSteps)) +
                            progress.phase
                    } else {
                        Tr.ui("启动引擎 / 加载模型…")
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val preview = vm.preview
                if (preview != null) {
                    Spacer(Modifier.height(10.dp))
                    Image(
                        bitmap = preview.asImageBitmap(),
                        contentDescription = "生成预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(MaterialTheme.shapes.medium),
                    )
                }
                Text(
                    text = Tr.ui("首次生成需要启动引擎并加载模型，可能需要数十秒。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (result != null) {
                SectionTitle("生成结果", "${CreationFormat.duration(result.elapsedMs)}")
                Spacer(Modifier.height(8.dp))
                Image(
                    bitmap = result.bitmap.asImageBitmap(),
                    contentDescription = "生成结果",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(result.width.toFloat() / result.height.toFloat())
                        .clip(MaterialTheme.shapes.medium),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "${result.width}×${result.height} · seed ${result.seed} · " +
                        CreationFormat.duration(result.elapsedMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                result.savedTo?.let { saved ->
                    Text(
                        text = saved,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = onSave, modifier = Modifier.fillMaxWidth()) {
                    Text(Tr.ui("保存到相册"))
                }
            }
        }
    }
}

// ----------------------------------------------------------------- library

@Composable
private fun CreationLibrary(
    vm: CreationViewModel,
    initialTab: Int,
    onBack: () -> Unit,
    onUseModel: (String) -> Unit,
    onImport: () -> Unit,
    onShowLicense: () -> Unit,
) {
    var tab by rememberSaveable(initialTab) { mutableIntStateOf(initialTab) }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text(Tr.ui("← 返回")) }
            Column(Modifier.weight(1f)) {
                Text(
                    Tr.ui("创造模型库"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    CreationDevice.socLabel(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onImport) {
                Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "导入模型")
            }
        }
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(Tr.ui("模型库")) })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(Tr.ui("在线仓库")) })
            Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text(Tr.ui("下载与导入")) })
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> CatalogTab(vm = vm, onUseModel = onUseModel)
                1 -> OnlineTab(vm = vm)
                else -> DownloadsTab(vm = vm, onImport = onImport, onShowLicense = onShowLicense)
            }
        }
    }
}

@Composable
private fun CatalogTab(vm: CreationViewModel, onUseModel: (String) -> Unit) {
    var deleteTarget by remember { mutableStateOf<InstalledCreationModel?>(null) }
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.updateQuery(it) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(Tr.ui("搜索内置模型，如 sdxl、anything、flux")) },
            singleLine = true,
            leadingIcon = {
                Icon(painterResource(R.drawable.ic_ms_search), contentDescription = null)
            },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            CreationFilter.entries.forEach { filter ->
                ChoiceChip(
                    label = filter.label,
                    selected = vm.filter == filter,
                    onClick = { vm.updateFilter(filter) },
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Tr.ui("下载源"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            ChoiceChip(
                label = "huggingface.co",
                selected = !vm.preferMirror,
                onClick = { vm.updatePreferMirror(false) },
            )
            ChoiceChip(
                label = "hf-mirror.com",
                selected = vm.preferMirror,
                onClick = { vm.updatePreferMirror(true) },
            )
        }
        Text(
            text = Tr.ui("内置清单离线可用；下载按钮才会访问网络。下载前请确认剩余存储空间。"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(4.dp))
        val catalog = vm.catalog
        val customInstalled = vm.installedModels.filter { CreationCatalog.byId(it.specId) == null }
        val showCustom = customInstalled.isNotEmpty() &&
            (vm.filter == CreationFilter.ALL || vm.filter == CreationFilter.INSTALLED)
        if (catalog.isEmpty() && !showCustom) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Text(
                    Tr.ui("没有匹配的模型"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Text(
                        text = Tr.ui(Tr.f("%s 个内置模型 · 推荐 %s 个", catalog.size, CreationCatalog.recommended().size)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showCustom) {
                    item {
                        Text(
                            text = Tr.ui("已安装的自定义 / 导入模型"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    items(customInstalled, key = { "installed:${it.id}" }) { model ->
                        InstalledModelRow(
                            model = model,
                            enabled = !vm.busy,
                            onUse = { onUseModel(model.id) },
                            onDelete = { deleteTarget = model },
                        )
                    }
                }
                items(catalog, key = { it.id }) { spec ->
                    SpecCard(
                        spec = spec,
                        vm = vm,
                        onUse = {
                            val installed = vm.installedFor(spec)
                            if (installed != null) onUseModel(installed.id)
                        },
                        onDelete = {
                            vm.installedFor(spec)?.let { deleteTarget = it }
                        },
                    )
                }
            }
        }
    }
    val target = deleteTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(Tr.ui("删除模型")) },
            text = { Text(Tr.ui(Tr.f("确定删除 %s？将同时删除本地模型文件。", target.name))) },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteModel(target.id)
                    deleteTarget = null
                }) { Text(Tr.ui("删除")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text(Tr.ui("取消")) }
            },
        )
    }
}

@Composable
private fun SpecCard(
    spec: CreationModelSpec,
    vm: CreationViewModel,
    onUse: () -> Unit,
    onDelete: () -> Unit,
) {
    val installed = vm.installedFor(spec)
    val supported = vm.supported(spec)
    val downloadingTask = if (vm.downloadBusy) {
        vm.downloadTask?.takeIf { it.title.contains(spec.name) }
    } else {
        null
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                InitialBadge(spec.name)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = spec.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (spec.recommended) {
                            Spacer(Modifier.width(6.dp))
                            Tag("推荐", MaterialTheme.colorScheme.primaryContainer)
                        }
                        if (installed != null) {
                            Spacer(Modifier.width(6.dp))
                            Tag("已安装", MaterialTheme.colorScheme.secondaryContainer)
                        }
                    }
                    Text(
                        text = "${spec.backend.label} · ${spec.approximateSize} · ${spec.generationSize}px",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = spec.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (spec.tags.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    spec.tags.forEach { tag -> Tag(tag, MaterialTheme.colorScheme.surfaceContainerHigh) }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (!supported) {
                Text(
                    text = Tr.ui("本机不支持：") + vm.unsupportedReason(spec),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (downloadingTask != null) {
                val fraction = if (downloadingTask.totalBytes > 0L) {
                    (downloadingTask.doneBytes.toFloat() / downloadingTask.totalBytes).coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${downloadingTask.state} · ${CreationFormat.bytes(downloadingTask.doneBytes)}" +
                        if (downloadingTask.totalBytes > 0L) {
                            " / ${CreationFormat.bytes(downloadingTask.totalBytes)}"
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (installed != null) {
                    TextButton(onClick = onDelete, enabled = !vm.busy && !vm.downloadBusy) {
                        Text(Tr.ui("删除"))
                    }
                    Button(onClick = onUse, enabled = !vm.busy) { Text(Tr.ui("使用")) }
                } else {
                    Text(
                        text = if (spec.isPackage) Tr.ui("多文件包") else Tr.ui("zip 包"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { vm.download(spec) },
                        enabled = supported && !vm.downloadBusy && !vm.importBusy && !vm.busy,
                    ) {
                        Text(
                            when {
                                !supported -> Tr.ui("不可用")
                                spec.isPackage -> Tr.ui(Tr.f("下载 %s 个文件", spec.source.files.size))
                                else -> Tr.ui("下载")
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InstalledModelRow(
    model: InstalledCreationModel,
    enabled: Boolean,
    onUse: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            InitialBadge(model.name)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${model.backend.label} · ${CreationFormat.bytes(model.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onDelete, enabled = enabled) { Text(Tr.ui("删除")) }
            Button(onClick = onUse, enabled = enabled) { Text(Tr.ui("使用")) }
        }
    }
}

@Composable
private fun OnlineTab(vm: CreationViewModel) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = vm.onlineQuery,
                onValueChange = { vm.updateOnlineQuery(it) },
                modifier = Modifier.weight(1f),
                placeholder = { Text(Tr.ui("检索 HuggingFace 仓库，如 anythingv5、sdxl")) },
                singleLine = true,
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.searchOnline() }, enabled = !vm.onlineLoading) {
                Text(Tr.ui("搜索"))
            }
        }
        Text(
            text = Tr.ui("可选功能：只检索可下载的 .zip 包，并在安装前校验 Local Dream 固定布局。") +
                Tr.ui("默认内置清单不需要网络。"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (vm.onlineLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (vm.onlineError.isNotBlank()) {
            Text(
                vm.onlineError,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        val repo = vm.selectedRepo
        Box(Modifier.weight(1f)) {
            if (repo != null) {
                RepoFilesView(vm = vm, repoId = repo)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (vm.onlineResults.isEmpty()) {
                        item {
                            Text(
                                Tr.ui("输入关键词后搜索。仓库必须提供 .zip 本地模型包才能安装。"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(vm.onlineResults, key = { it.id }) { item ->
                        RepoCard(item, onClick = { vm.openRepo(item.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun RepoCard(repo: CreationRemoteRepo, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                repo.id,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    repo.pipeline.takeIf { it.isNotBlank() },
                    if (repo.downloads > 0) "↓ ${compact(repo.downloads)}" else null,
                    if (repo.likes > 0) "♥ ${compact(repo.likes.toLong())}" else null,
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RepoFilesView(vm: CreationViewModel, repoId: String) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { vm.closeRepo() }) { Text(Tr.ui("← 返回")) }
            Text(
                repoId,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (vm.repoLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (vm.onlineError.isNotBlank()) {
            Text(
                vm.onlineError,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    Tr.ui("选择 zip 包下载；下载完成后自动校验布局并安装。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(vm.repoFiles, key = { it.path }) { file ->
                RemoteFileRow(
                    file = file,
                    enabled = !vm.downloadBusy && !vm.importBusy && !vm.busy,
                    onDownload = { vm.downloadRepoZip(repoId, file) },
                )
            }
            if (!vm.repoLoading && vm.repoFiles.isEmpty()) {
                item {
                    Text(
                        Tr.ui("该仓库没有可安装的 zip 包。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteFileRow(file: CreationRemoteFile, enabled: Boolean, onDownload: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (file.size > 0L) {
                    Text(
                        CreationFormat.bytes(file.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(onClick = onDownload, enabled = enabled) { Text(Tr.ui("下载并导入")) }
        }
    }
}

@Composable
private fun DownloadsTab(vm: CreationViewModel, onImport: () -> Unit, onShowLicense: () -> Unit) {
    val task = vm.downloadTask
    val zips = vm.downloadedZips
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            SectionTitle("当前的下载任务", null)
        }
        item {
            if (task == null) {
                Text(
                    Tr.ui("没有下载任务。在「模型库」点下载，或在「在线仓库」下载 zip。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                DownloadTaskCard(vm, task)
            }
        }
        item {
            Spacer(Modifier.height(4.dp))
            HorizontalDivider()
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("已下载 / 导入的 zip", null, Modifier.weight(1f))
                TextButton(onClick = onImport, enabled = !vm.importBusy) { Text(Tr.ui("导入新 zip")) }
            }
        }
        if (vm.importBusy) {
            item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    vm.importProgress ?: Tr.ui("正在导入…"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (zips.isEmpty()) {
            item {
                Text(
                    Tr.ui("没有 zip 文件。导入成功后 zip 会自动删除；失败时保留在这里以便重试。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(zips, key = { it.absolutePath }) { file ->
                ZipRow(
                    file = file,
                    enabled = !vm.importBusy && !vm.busy && !vm.downloadBusy,
                    onImport = { vm.importDownloadedZip(file, null) },
                    onDelete = { vm.deleteDownloadedZip(file) },
                )
            }
        }
        item {
            TextButton(onClick = onShowLicense) {
                Text(
                    Tr.ui("许可与来源（CC BY-NC 4.0）"),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun DownloadTaskCard(vm: CreationViewModel, task: CreationTaskUi) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                task.title.ifBlank { Tr.ui("下载任务") },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val fraction = if (task.totalBytes > 0L) {
                (task.doneBytes.toFloat() / task.totalBytes).coerceIn(0f, 1f)
            } else {
                0f
            }
            if (task.state == "下载中" || task.state == "准备下载…" || task.state == "校验中") {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            }
            Text(
                text = buildString {
                    append(task.state)
                    if (task.doneBytes > 0L) append(" · ${CreationFormat.bytes(task.doneBytes)}")
                    if (task.totalBytes > 0L) append(" / ${CreationFormat.bytes(task.totalBytes)}")
                    if (task.error.isNotBlank()) append(" · ${task.error}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                if (vm.downloadBusy) {
                    TextButton(onClick = { vm.cancelDownload() }) { Text(Tr.ui("取消下载")) }
                } else {
                    TextButton(onClick = { vm.clearDownloadTask() }) { Text(Tr.ui("清除")) }
                }
            }
        }
    }
}

@Composable
private fun ZipRow(file: File, enabled: Boolean, onImport: () -> Unit, onDelete: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    CreationFormat.bytes(file.length()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onDelete, enabled = enabled) { Text(Tr.ui("删除")) }
            Button(onClick = onImport, enabled = enabled) { Text(Tr.ui("导入")) }
        }
    }
}

// ---------------------------------------------------------------- dialogs

@Composable
private fun ImportDialog(
    vm: CreationViewModel,
    onDismiss: () -> Unit,
    onPickLocal: (CreationBackendType?) -> Unit,
    onImportZip: (File, CreationBackendType?) -> Unit,
) {
    var type by remember { mutableStateOf<CreationBackendType?>(null) }
    var selectedZip by remember { mutableStateOf<File?>(null) }
    var typeMenu by remember { mutableStateOf(false) }
    val zips = vm.downloadedZips
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Tr.ui("导入创造模型")) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    Tr.ui("可导入 Local Dream 固定布局的 zip（SD1.5 / SDXL / Anima / DiT）。") +
                        Tr.ui("压缩包内的文件会被平铺到模型目录。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Text(Tr.ui("模型类型"), style = MaterialTheme.typography.labelMedium)
                Box {
                    OutlinedButton(onClick = { typeMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(type?.label ?: Tr.ui("自动识别"))
                    }
                    DropdownMenu(expanded = typeMenu, onDismissRequest = { typeMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(Tr.ui("自动识别")) },
                            onClick = {
                                type = null
                                typeMenu = false
                            },
                        )
                        CreationBackendType.entries.forEach { backend ->
                            DropdownMenuItem(
                                text = { Text("${backend.label}（${backend.cliType}）") },
                                onClick = {
                                    type = backend
                                    typeMenu = false
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    Tr.ui("已下载的 zip"),
                    style = MaterialTheme.typography.labelMedium,
                )
                if (zips.isEmpty()) {
                    Text(
                        Tr.ui("没有可用的 zip，点下方「选择本地 zip」。"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    zips.take(6).forEach { file ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectedZip = file },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedZip?.absolutePath == file.absolutePath,
                                onClick = { selectedZip = file },
                            )
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    Tr.ui("选择类型可以避免 DiT 子类型识别失败；不确定时保持「自动识别」。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val zip = selectedZip
                if (zip != null) {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { onImportZip(zip, type) },
                        enabled = !vm.importBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(Tr.ui(Tr.f("导入 %s", zip.name))) }
                }
            }
        },
        confirmButton = {
            OutlinedButton(
                onClick = { onPickLocal(type) },
                enabled = !vm.importBusy,
            ) { Text(Tr.ui("选择本地 zip…")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(Tr.ui("关闭")) }
        },
    )
}

@Composable
private fun BuildStepsDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Tr.ui("让创造引擎可用：剩余构建步骤")) },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp)) {
                item {
                    Text(
                        Tr.ui("本页不会伪造生成结果。原生库缺失时，下面是让生成可用的确切工作。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                items(CreationEngine.BUILD_STEPS) { step ->
                    Text(
                        step,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        Tr.ui("详细集成命令见 docs/creation-handoff.md。"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(Tr.ui("关闭")) }
        },
    )
}

@Composable
private fun LicenseDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(Tr.ui("来源与许可")) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text(
                    Tr.ui("本创造功能移植自 Local Dream（https://github.com/xororz/local-dream），") +
                        Tr.ui("Copyright (c) xororz 及贡献者，采用 Attribution-NonCommercial 4.0 ") +
                        Tr.ui("International（CC BY-NC 4.0）许可。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    Tr.ui("本移植同样仅限非商业用途。完整许可文本见 ") +
                        "app/src/main/assets/creation/LICENSE-local-dream.txt，" +
                        Tr.ui("归属声明见 app/src/main/assets/creation/NOTICE.txt。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    Tr.ui("模型权重由各自的作者发布，请遵守对应模型仓库的许可；") +
                        Tr.ui("Local Dream 的下载清单仅提供地址，不重新分发权重。"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(Tr.ui("关闭")) }
        },
    )
}

// ---------------------------------------------------------------- helpers

@Composable
private fun SectionTitle(title: String, trailing: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Tag(text: String, container: Color) {
    Surface(
        color = container,
        shape = MaterialTheme.shapes.extraSmall,
        modifier = Modifier.padding(end = 4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun ChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier
            .padding(end = 8.dp, bottom = 4.dp)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = Tr.ui(label),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun InitialBadge(name: String) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.size(42.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = name.trim().take(1).uppercase(Locale.US).ifBlank { "M" },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

private fun compact(value: Long): String = when {
    value >= 1_000_000 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> value.toString()
}
