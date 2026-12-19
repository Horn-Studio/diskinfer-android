package com.hornstudio.diskinfer
import com.hornstudio.diskinfer.i18n.Tr

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hornstudio.diskinfer.ui.ApiManagerScreen
import com.hornstudio.diskinfer.ui.CreationScreen
import com.hornstudio.diskinfer.ui.FineTuneScreen
import com.hornstudio.diskinfer.ui.HomeScreen
import com.hornstudio.diskinfer.ui.WorkerMonitorScreen
import com.hornstudio.diskinfer.ui.ModelBrowserScreen
import com.hornstudio.diskinfer.ui.RunScreen
import com.hornstudio.diskinfer.ui.SettingsScreen
import com.hornstudio.diskinfer.ui.ClusterScreen
import androidx.compose.runtime.collectAsState
import com.hornstudio.diskinfer.ui.RemoteWebViewDialog
import com.hornstudio.diskinfer.ui.theme.DiskinferTheme
import com.hornstudio.diskinfer.optional.OptionalBackendManager
import com.hornstudio.diskinfer.update.AppUpdateDialog
import com.hornstudio.diskinfer.update.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

const val APP_VERSION = "1.2.1"

/**
 * Bottom navigation routes.
 *
 * [CREATION] and [FINETUNE] are optional: the tabs (and the screens behind them)
 * only exist while the matching optional backend package is installed, so a
 * fresh install without imported zips shows only the other entries.
 */
private enum class AppTab(val label: String, val iconRes: Int) {
    MODELS("模型", R.drawable.ic_ms_database),
    CHAT("对话", R.drawable.ic_ms_forum),
    CREATION("画图", R.drawable.ic_ms_brush),
    FINETUNE("微调", R.drawable.ic_ms_tune),
    CLUSTER("集群", R.drawable.ic_ms_hub),
    SETTINGS("设置", R.drawable.ic_ms_settings),
}

class MainActivity : ComponentActivity() {

    /**
     * A zip shared/opened from another app (ACTION_SEND / ACTION_VIEW). The
     * Compose tree consumes it once and installs it as an optional backend.
     */
    private val pendingSharedUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tr.init(this)
        pendingSharedUri.value = sharedZipUri(intent)

        setContent {
            val baseDensity = LocalDensity.current
            val uiDensity = remember {
                runCatching {
                    val dm = DisplayMetrics()
                    val displayManager = getSystemService(DisplayManager::class.java)
                    displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(dm)
                    val currentDisplayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        display?.displayId ?: Display.DEFAULT_DISPLAY
                    } else {
                        @Suppress("DEPRECATION")
                        windowManager.defaultDisplay.displayId
                    }
                    // Emulators such as MuMu run each app on a private virtual
                    // display that ignores the system display-size override.
                    // Follow the default display's density there so the UI is
                    // the same physical size as the rest of the system.
                    if (currentDisplayId != Display.DEFAULT_DISPLAY && dm.density > 0.5f) {
                        Density(dm.density, baseDensity.fontScale)
                    } else {
                        baseDensity
                    }
                }.getOrDefault(baseDensity)
            }
            CompositionLocalProvider(LocalDensity provides uiDensity) {
                DiskinferApp(
                    sharedUri = pendingSharedUri.value,
                    onSharedUriConsumed = { pendingSharedUri.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = sharedZipUri(intent)
        if (uri != null) pendingSharedUri.value = uri
    }

    /** Extracts the stream of a shared/opened zip, ignoring unrelated intents. */
    private fun sharedZipUri(intent: Intent?): Uri? {
        if (intent == null) return null
        val mime = intent.type?.lowercase()
        if (mime != null && !mime.contains("zip") && mime != "application/octet-stream") return null
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            else -> null
        } ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "content" && scheme != "file") return null
        return uri
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiskinferApp(
    sharedUri: Uri?,
    onSharedUriConsumed: () -> Unit,
    vm: AppViewModel = viewModel(),
) {
    val settings = vm.settings
    val systemDark = isSystemInDarkTheme()
    val dark = when (settings.themeMode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    DiskinferTheme(darkTheme = dark, dynamicColor = settings.dynamicColor) {
        DiskinferAppContent(vm, sharedUri, onSharedUriConsumed)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiskinferAppContent(
    vm: AppViewModel,
    sharedUri: Uri?,
    onSharedUriConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    LaunchedEffect(vm.settings.keepScreenOn) {
        view.keepScreenOn = vm.settings.keepScreenOn
    }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var tabRoute by rememberSaveable { mutableStateOf(AppTab.MODELS.name) }
    var showSessions by remember { mutableStateOf(false) }
    var showModelSearch by remember { mutableStateOf(false) }
    var showApiManager by remember { mutableStateOf(false) }
    var showRemoteWeb by remember { mutableStateOf(false) }
    var settingsRemoteToken by remember { mutableIntStateOf(0) }
    var appUpdate by remember { mutableStateOf<UpdateManager.AppUpdate?>(null) }
    var updateDownloading by remember { mutableStateOf(false) }
    val updateUnregister = remember { mutableStateOf<(() -> Unit)?>(null) }

    // Check the public ModelScope manifest once per launch (unless the user opted
    // out). BuildConfig.VERSION_CODE is this full client's own version (8), so a
    // released full-client APK is compared against the full-client release line;
    // the small main app package in the same manifest is ignored by checkApp.
    LaunchedEffect(Unit) {
        val appContext = context.applicationContext
        runCatching {
            withContext(Dispatchers.IO) {
                UpdateManager.checkApp(appContext, BuildConfig.VERSION_CODE)
            }
        }.onSuccess { appUpdate = it }
    }
    // Creation / fine-tuning native backends are arm64-only (x86_64 is kept for
    // emulator testing). Cluster inference itself is plain llama.cpp, so it is
    // available on all three shipped ABIs, including 32-bit ARM.
    val experimentalTabs = remember {
        android.os.Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }
    }
    val clusterSupported = remember {
        android.os.Build.SUPPORTED_ABIS.any {
            it == "arm64-v8a" || it == "armeabi-v7a" || it == "x86_64"
        }
    }
    // The fine-tune / creation tabs only exist while the matching optional
    // backend package is installed (Settings → 可选引擎 / shared zip import).
    val optionalBackends = vm.optionalBackends
    val showCreationTab = experimentalTabs &&
        optionalBackends.any { it.kind == OptionalBackendManager.KIND_CREATION }
    val showFinetuneTab = experimentalTabs &&
        optionalBackends.any { it.kind == OptionalBackendManager.KIND_FINETUNE }
    val tabs = remember(showCreationTab, showFinetuneTab, clusterSupported) {
        buildList {
            add(AppTab.MODELS)
            add(AppTab.CHAT)
            if (showCreationTab) add(AppTab.CREATION)
            if (showFinetuneTab) add(AppTab.FINETUNE)
            if (clusterSupported) add(AppTab.CLUSTER)
            add(AppTab.SETTINGS)
        }
    }
    val tab = tabs.firstOrNull { it.name == tabRoute } ?: AppTab.MODELS
    LaunchedEffect(tabs) {
        if (tabs.none { it.name == tabRoute }) tabRoute = AppTab.MODELS.name
    }
    var pendingPick by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    val engineStatus by vm.engineStatus.collectAsState()
    val clusterState by vm.clusterState.collectAsState()
    var wasClusterMonitor by remember { mutableStateOf(false) }
    LaunchedEffect(vm.clusterMonitor) {
        if (wasClusterMonitor && !vm.clusterMonitor) tabRoute = AppTab.MODELS.name
        wasClusterMonitor = vm.clusterMonitor
    }

    val llamaVersion = remember {
        vm.engineList.firstOrNull { it.apiFlavor == "llamacpp" }?.version ?: "unknown"
    }

    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (_: Exception) {
        }
        vm.addModelFromUri(uri) { result ->
            result.onSuccess { model ->
                scope.launch { snackbarHostState.showSnackbar(Tr.f("已添加 %s", model.displayName)) }
            }.onFailure { e ->
                scope.launch { snackbarHostState.showSnackbar(Tr.f("添加失败：%s", e.message.orEmpty())) }
            }
        }
    }

    val engineImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.importEnginePack(uri) { result ->
            result.onSuccess { spec ->
                scope.launch { snackbarHostState.showSnackbar(Tr.f("已导入引擎 %s", spec.displayName)) }
            }.onFailure { e ->
                scope.launch { snackbarHostState.showSnackbar(Tr.f("导入失败：%s", e.message.orEmpty())) }
            }
        }
    }

    val optionalImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        vm.installOptionalBackend(uri) { result ->
            result.onSuccess { backend ->
                scope.launch {
                    snackbarHostState.showSnackbar(Tr.f("已导入可选引擎 %s", backend.summary()))
                }
            }.onFailure { e ->
                scope.launch { snackbarHostState.showSnackbar(Tr.f("导入可选引擎失败：%s", e.message.orEmpty())) }
            }
        }
    }

    // A zip opened/shared from another app: install it once the UI is ready.
    LaunchedEffect(sharedUri) {
        val uri = sharedUri ?: return@LaunchedEffect
        onSharedUriConsumed()
        vm.installOptionalBackend(uri) { result ->
            result.onSuccess { backend ->
                scope.launch {
                    snackbarHostState.showSnackbar(
                        if (backend.kind == OptionalBackendManager.KIND_FINETUNE ||
                            backend.kind == OptionalBackendManager.KIND_CREATION
                        ) {
                            Tr.f("已从分享导入可选引擎 %s，对应 Tab 已显示", backend.summary())
                        } else {
                            Tr.f("已从分享导入可选引擎 %s", backend.summary())
                        },
                    )
                }
            }.onFailure { e ->
                scope.launch {
                    snackbarHostState.showSnackbar(Tr.f("分享的 zip 不是有效的可选引擎包：%s", e.message.orEmpty()))
                }
            }
        }
    }

    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openDocument.launch(arrayOf("*/*"))
        else scope.launch { snackbarHostState.showSnackbar("没有存储权限，将尝试复制到 App 目录读取") ; openDocument.launch(arrayOf("*/*")) }
    }

    fun pickModel() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted || Build.VERSION.SDK_INT >= 33) {
            openDocument.launch(arrayOf("*/*"))
        } else {
            storagePermission.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }


    val error = vm.lastError

    BackHandler(enabled = showModelSearch) { showModelSearch = false }
    BackHandler(enabled = tab != AppTab.MODELS && !showModelSearch && !showApiManager) {
        tabRoute = AppTab.MODELS.name
    }

    LaunchedEffect(vm.redirectToModels) {
        if (vm.redirectToModels) {
            tabRoute = AppTab.MODELS.name
            vm.consumeRedirectToModels()
        }
    }

    val showStats = vm.clusterMonitor || (!showApiManager && !showModelSearch &&
        (tab == AppTab.MODELS || tab == AppTab.CLUSTER))
    if (showStats) {
        LaunchedEffect(view, vm) {
            view.findViewTreeLifecycleOwner()?.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.monitorSystemStats()
            }
        }
    }
    if (vm.clusterMonitor) {
        WorkerMonitorScreen(
            stats = vm.systemStats,
            workerRunning = vm.clusterWorkerRunning,
            layerStart = clusterState.commandStart,
            layerEnd = clusterState.commandEnd,
            currentLayer = vm.clusterWorkerLayer,
            generatedTokens = vm.clusterWorkerTokens,
            message = vm.clusterEngineMessage,
        )
        return
    }

    LaunchedEffect(vm.engineLoaded, vm.clusterMasterArgs) {
        if (vm.engineLoaded && vm.clusterMasterArgs.isNotEmpty() && !vm.clusterMonitor) {
            tabRoute = AppTab.CHAT.name
        }
    }

    Scaffold(
        topBar = {
            if (!showApiManager) {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (showModelSearch) Tr.ui("搜索模型") else "diskinfer",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (showModelSearch) Tr.ui("GGUF / mmproj · 下载到 App 私有目录") else when (tab) {
                                AppTab.CHAT -> vm.engineLabel
                                AppTab.CREATION -> Tr.ui("画图 · Stable Diffusion / 图像")
                                AppTab.FINETUNE -> Tr.ui("微调 · 实验性")
                                AppTab.CLUSTER -> Tr.ui("手机集群 · 协同推理")
                                else -> "diskinfer $APP_VERSION - llama.cpp $llamaVersion"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    if (showModelSearch) {
                        TextButton(onClick = { showModelSearch = false }) { Text(Tr.ui("返回")) }
                        return@TopAppBar
                    }
                    if (tab == AppTab.CHAT && (vm.clusterMasterArgs.isNotEmpty() || vm.clusterWorkerRunning)) {
                        TextButton(onClick = { vm.stopClusterEngine() }) { Text(Tr.ui("释放集群")) }
                    }
                    when (tab) {
                        AppTab.MODELS -> IconButton(onClick = { pickModel() }) {
                            Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "添加模型")
                        }
                        AppTab.CHAT -> {
                            IconButton(onClick = { vm.newSession() }, enabled = vm.sessionsReady) {
                                Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "新对话")
                            }
                            IconButton(onClick = { showSessions = true }, enabled = vm.sessionsReady) {
                                Icon(painterResource(R.drawable.ic_ms_history), contentDescription = "历史对话")
                            }
                        }
                        else -> Unit
                    }
                    IconButton(onClick = { showApiManager = true }) {
                        Icon(painterResource(R.drawable.ic_ms_api), contentDescription = "API 管理器")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
            }
        },
        bottomBar = {
            if (!showModelSearch && !showApiManager) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                tabs.forEach { entry ->
                    NavigationBarItem(
                        selected = tab == entry,
                        onClick = { tabRoute = entry.name },
                        icon = { Icon(painterResource(entry.iconRes), contentDescription = null) },
                        label = { Text(Tr.ui(entry.label)) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (showApiManager) {
                ApiManagerScreen(
                    onBack = { showApiManager = false },
                    onOpenSettings = { showApiManager = false; tabRoute = AppTab.SETTINGS.name },
                )
            } else if (showModelSearch) {
                ModelBrowserScreen(
                    source = com.hornstudio.diskinfer.data.ModelSource.from(vm.settings.modelSource),
                    downloads = vm.downloads,
                    onDownload = { source, repoId, gguf, vision -> vm.startRepoDownload(source, repoId, gguf, vision) },
                )
            } else when (tab) {
                AppTab.MODELS -> HomeScreen(
                    models = vm.models.models,
                    selectedModel = vm.currentModel,
                    settings = vm.settings,
                    engineLabel = vm.engineLabel,
                    status = engineStatus,
                    onAddModel = { pickModel() },
                    onAddRemoteModel = {
                        settingsRemoteToken += 1
                        tabRoute = AppTab.SETTINGS.name
                    },
                    parallelModels = vm.parallelModels,
                    onStartParallel = { vm.startParallel(it) },
                    onOpenParallelConfig = {
                        vm.openParallelConfig(it)
                        tabRoute = AppTab.CLUSTER.name
                    },
                    onSaveParallelConfig = { vm.saveParallelConfig(it) },
                    onOpenModelSearch = { showModelSearch = true },
                    onSelectModel = { vm.selectModel(it.id) },
                    onSetVisionTower = { vm.setVisionTower(it) },
                    onDeleteModel = { vm.removeModel(it.id) },
                    onRenameModel = { m, name -> vm.renameModel(m.id, name) },
                    loadUi = vm.loadUi,
                    engineLoaded = vm.engineLoaded,
                    loadHighlight = vm.loadHighlight,
                    systemStats = vm.systemStats,
                    onLoadModel = { vm.loadModel() },
                    onUnloadModel = { vm.unloadModel() },
                    onOpenChat = { tabRoute = AppTab.CHAT.name },
                    onOpenSettings = { tabRoute = AppTab.SETTINGS.name },
                    onApiCopy = {
                        val port = vm.settings.apiPort
                        val host = if (vm.settings.apiLan) "0.0.0.0" else "127.0.0.1"
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("api", "http://$host:$port/v1"))
                        scope.launch { snackbarHostState.showSnackbar(Tr.t("API 地址已复制")) }
                    },
                )
                AppTab.CHAT -> if (!vm.sessionsReady) {
                    LaunchedEffect(vm) { vm.prepareChat() }
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                } else RunScreen(
                    model = vm.currentModel,
                    engineLabel = vm.engineLabel,
                    settings = vm.settings,
                    messages = vm.messages,
                    isGenerating = vm.isGenerating,
                    generation = vm.generationUi,
                    engineStatus = engineStatus,
                    layerProgressSupported = vm.engineSpec.supportsLayerProgress,
                    thinkingSupported = vm.currentModel?.supportsThinking == true,
                    visionAvailable = vm.visionReady,
                    onToggleThinking = { vm.updateSettings(vm.settings.copy(thinking = !vm.settings.thinking)) },
                    onSend = { text, image, imageName, fileName, fileText ->
                        vm.sendMessage(text, image, imageName ?: "", fileName, fileText)
                    },
                    onStop = { vm.stopGeneration() },
                )
                AppTab.CREATION -> CreationScreen()
                AppTab.FINETUNE -> FineTuneScreen()
                AppTab.CLUSTER -> ClusterScreen(
                    snapshot = clusterState,
                    onStart = { name, port -> vm.startCluster(name, port) },
                    onJoin = { host, port, code -> vm.joinCluster(host, port, code) },
                    onDiscover = { vm.discoverCluster() },
                    onStop = { vm.stopCluster() },
                    onRotateCode = { vm.rotateClusterCode() },
                    currentModelName = vm.currentModel?.displayName ?: "",
                    clusterMessage = vm.clusterEngineMessage,
                    workerRunning = vm.clusterWorkerRunning,
                    workerLayer = vm.clusterWorkerLayer,
                    workerTokens = vm.clusterWorkerTokens,
                    engineLoaded = vm.engineLoaded,
                    localFreeMiB = (vm.systemStats.memTotalMiB - vm.systemStats.memUsedMiB).toInt().coerceAtLeast(0),
                    transferProgress = clusterState.transferProgress,
                    transferMessage = clusterState.transferMessage,
                    pleSplitEnabled = vm.pleSplitEnabled,
                    onPleSplitChange = { vm.updatePleSplitEnabled(it) },
                    clusterPleMessage = vm.clusterPleMessage,
                    onDistributeModel = { host -> vm.distributeCurrentModel(host) },
                    onDistributeShard = { host, split -> vm.distributeShard(host, split) },
                    onStartMaster = { host, port, split, total -> vm.startClusterInference(host, port, split, total) },
                    onStartWorker = { port, split -> vm.startClusterWorker(port, split) },
                    onStopEngine = { vm.stopClusterEngine() },
                )
                AppTab.SETTINGS -> SettingsScreen(
                    settings = vm.settings,
                    models = vm.models.models,
                    estimateModel = vm.estimateModel,
                    engines = vm.engineList,
                    engineAbi = vm.registry.abi,
                    engineStatus = engineStatus,
                    onChange = { vm.updateSettings(it) },
                    onSelectEngine = { vm.selectEngine(it.id) },
                    onSelectEstimateModel = { m -> vm.updateSettings(vm.settings.copy(estimateModelId = m?.id)) },
                    onChangeSelectedModel = { id -> vm.selectModel(id) },
                    onImportEngine = { engineImport.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    onDeleteEngine = { id -> vm.deleteImportedEngine(id) },
                    optionalBackends = optionalBackends,
                    optionalBusy = vm.optionalBusy,
                    onImportOptionalBackend = {
                        optionalImport.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onDeleteOptionalBackend = { id ->
                        vm.deleteOptionalBackend(id) { removed ->
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    if (removed) "已卸载可选引擎，对应 Tab 已隐藏" else "卸载失败：未找到该可选引擎"
                                )
                            }
                        }
                    },
                    onOpenUrl = { url ->
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }.onFailure {
                            scope.launch { snackbarHostState.showSnackbar("没有可打开该链接的浏览器") }
                        }
                    },
                    onOpenApiManager = { showApiManager = true },
                    onClearCache = {
                        scope.launch {
                            val freed = withContext(Dispatchers.IO) {
                                val before = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                                context.cacheDir.deleteRecursively()
                                context.cacheDir.mkdirs()
                                before
                            }
                            snackbarHostState.showSnackbar(
                                Tr.f("缓存已清理：%.1f MiB", freed / 1024.0 / 1024.0)
                            )
                        }
                    },
                    remoteBusy = vm.remoteBusy,
                    remoteMessage = vm.remoteMessage,
                    onMountRemote = { url, user, pass -> vm.mountRemoteModel(url, user, pass) },
                    onOpenRemoteWeb = { showRemoteWeb = true },
                    remoteFocusToken = settingsRemoteToken,
                    rootGranted = vm.rootGranted,
                    rootBusy = vm.rootBusy,
                    rootMessage = vm.rootMessage,
                    onRequestRoot = { vm.requestRoot() },
                    componentUpdates = vm.componentUpdates,
                    componentCheckBusy = vm.componentCheckBusy,
                    componentCheckError = vm.componentCheckError,
                    componentChecked = vm.componentChecked,
                    componentInstallBusy = vm.componentInstallBusy,
                    componentInstallKey = vm.componentInstallKey,
                    componentDownloadState = vm.componentDownloadState,
                    onCheckComponentUpdates = { vm.checkComponentUpdates() },
                    onInstallComponentUpdate = { info, file ->
                        vm.installComponentUpdate(info, file) { result ->
                            result.onSuccess { summary ->
                                scope.launch {
                                    snackbarHostState.showSnackbar(Tr.f("已安装组件 %s", summary))
                                }
                            }.onFailure { e ->
                                scope.launch {
                                    snackbarHostState.showSnackbar(Tr.f("组件安装失败：%s", e.message ?: Tr.t("未知错误")))
                                }
                            }
                        }
                    },
                    onClearFinetuneRuns = {
                        scope.launch {
                            val removed = withContext(Dispatchers.IO) {
                                val dir = File(context.filesDir, "finetune/runs")
                                val count = dir.listFiles()?.size ?: 0
                                dir.deleteRecursively()
                                count
                            }
                            snackbarHostState.showSnackbar(Tr.f("已删除 %s 个微调运行记录", removed))
                        }
                    },
                )
            }
        }
    }

    if (showSessions) {
        ModalBottomSheet(
            onDismissRequest = { showSessions = false },
            sheetState = sheetState,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = Tr.ui("历史对话"),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        vm.newSession()
                        showSessions = false
                    }) { Text(Tr.ui("新对话")) }
                }
                Spacer(Modifier.height(4.dp))
                LazyColumn {
                    items(vm.sessions.sessions, key = { it.id }) { session ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    vm.switchSession(session.id)
                                    showSessions = false
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = session.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = Tr.ui(Tr.f("%s 条消息", session.messages.size)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (session.id == vm.sessions.currentId) {
                                Text(
                                    Tr.ui("当前"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            IconButton(onClick = { vm.deleteSession(session.id) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "删除")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showRemoteWeb) {
        RemoteWebViewDialog(
            onDismiss = { showRemoteWeb = false },
            onPickUrl = { url ->
                runCatching {
                    val cb = context.getSystemService(ClipboardManager::class.java)
                    cb?.setPrimaryClip(ClipData.newPlainText("remote-model", url))
                }
                showRemoteWeb = false
                if (url.substringBefore('?').endsWith(".json", ignoreCase = true)) {
                    vm.mountRemoteModel(url, "", "")
                    scope.launch { snackbarHostState.showSnackbar("已复制链接并开始挂载 manifest；需要账号请回设置填写") }
                } else {
                    scope.launch { snackbarHostState.showSnackbar("直链已复制，请回设置粘贴到 manifest 地址") }
                }
            },
        )
    }

    appUpdate?.let { update ->
        AppUpdateDialog(
            update = update,
            downloading = updateDownloading,
            onCancel = { if (!updateDownloading) appUpdate = null },
            onSkipVersion = {
                UpdateManager.markSkippedVersion(context, update.versionCode)
                appUpdate = null
            },
            onNever = {
                UpdateManager.markNever(context)
                appUpdate = null
            },
            onUpdate = {
                if (!updateDownloading) {
                    runCatching {
                        val id = UpdateManager.downloadApk(context, update)
                        updateDownloading = true
                        updateUnregister.value?.invoke()
                        updateUnregister.value = UpdateManager.registerDownloadReceiver(
                            context,
                            id,
                            onReady = { file ->
                                updateDownloading = false
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        val digest = runCatching { UpdateManager.sha256(file) }.getOrNull()
                                        val expected = update.sha256
                                        expected.isBlank() || digest.equals(expected, ignoreCase = true)
                                    }
                                    if (ok) {
                                        if (!UpdateManager.installApk(context, file)) {
                                            snackbarHostState.showSnackbar("无法打开安装界面，请检查「安装未知应用」权限")
                                        }
                                    } else {
                                        snackbarHostState.showSnackbar("更新包校验失败，请重试")
                                    }
                                }
                            },
                            onError = { msg ->
                                updateDownloading = false
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            },
                        )
                        appUpdate = null
                        scope.launch { snackbarHostState.showSnackbar("开始下载完整版更新…") }
                    }.onFailure {
                        scope.launch { snackbarHostState.showSnackbar(Tr.f("下载失败：%s", it.message ?: Tr.t("网络错误"))) }
                    }
                }
            },
        )
    }

    if (error != null) {
        AlertDialog(
            onDismissRequest = { vm.clearError() },
            confirmButton = {
                TextButton(onClick = { vm.clearError() }) { Text(Tr.ui("知道了")) }
            },
            title = { Text(Tr.ui("提示")) },
            text = { Text(Tr.ui(error)) },
        )
    }
}
