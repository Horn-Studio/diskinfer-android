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
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hornstudio.diskinfer.ui.ApiManagerScreen
import com.hornstudio.diskinfer.ui.HomeScreen
import com.hornstudio.diskinfer.ui.WorkerMonitorScreen
import com.hornstudio.diskinfer.ui.ModelBrowserScreen
import com.hornstudio.diskinfer.ui.RunScreen
import com.hornstudio.diskinfer.ui.SettingsScreen
import com.hornstudio.diskinfer.ui.ClusterScreen
import androidx.compose.runtime.collectAsState
import com.hornstudio.diskinfer.ui.RemoteWebViewDialog
import com.hornstudio.diskinfer.ui.theme.DiskinferTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.engine.EngineSpec
import com.hornstudio.diskinfer.minimal.MinimalChatActivity

const val APP_VERSION = "1.1.1"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tr.init(this)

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
                DiskinferApp()
            }
        }
    }

    /**
     * 极简模式：把模型和引擎信息交给 :minimal 进程里的 MinimalChatActivity，
     * 然后结束主界面。主进程只用于 Compose UI，启动完极简 Activity 后直接杀掉，
     * 省掉整个 Compose/Material3 运行时的内存；引擎由 :minimal 进程自己拉起。
     */
    fun launchMinimalChat(model: ModelEntry?, engine: EngineSpec) {
        if (model == null) return
        val intent = Intent(this, MinimalChatActivity::class.java).apply {
            putExtra(MinimalChatActivity.EXTRA_MODEL_JSON, model.toJson().toString())
            putExtra(MinimalChatActivity.EXTRA_ENGINE_ID, engine.id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(intent)
        finishAndRemoveTask()
        // 等极简 Activity 和它自己的引擎起来后，释放主进程（Compose 运行时）。
        // 引擎属于 :minimal 进程，主进程退出不会影响它。
        Handler(Looper.getMainLooper()).postDelayed({
            Process.killProcess(Process.myPid())
        }, 1500)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiskinferApp(vm: AppViewModel = viewModel()) {
    val settings = vm.settings
    val systemDark = isSystemInDarkTheme()
    val dark = when (settings.themeMode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    DiskinferTheme(darkTheme = dark, dynamicColor = settings.dynamicColor) {
        // 设置里的主题可以覆盖系统深浅色，系统栏颜色/图标要跟着应用主题走，
        // 否则强制深色时状态栏会保留浅色主题的白底。
        val view = LocalView.current
        val activityContext = LocalContext.current
        val backgroundColor = MaterialTheme.colorScheme.background
        SideEffect {
            val window = (activityContext as? android.app.Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = backgroundColor.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = backgroundColor.toArgb()
            androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        DiskinferAppContent(vm)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiskinferAppContent(vm: AppViewModel) {
    val context = LocalContext.current
    val view = LocalView.current
    LaunchedEffect(vm.settings.keepScreenOn) {
        view.keepScreenOn = vm.settings.keepScreenOn
    }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showSessions by remember { mutableStateOf(false) }
    var showModelSearch by remember { mutableStateOf(false) }
    var showApiManager by remember { mutableStateOf(false) }
    var showRemoteWeb by remember { mutableStateOf(false) }
    var settingsRemoteToken by remember { mutableIntStateOf(0) }
    // Stable Diffusion and fine-tuning backends are not bundled. Their upstream
    // projects are linked from Settings. Cluster inference remains available on
    // all three shipped ABIs, including 32-bit ARM.
    val clusterSupported = remember {
        android.os.Build.SUPPORTED_ABIS.any {
            it == "arm64-v8a" || it == "armeabi-v7a" || it == "x86_64"
        }
    }
    val clusterTab = 2
    val settingsTab = 3
    LaunchedEffect(Unit) {
        // Older builds had Creation / Fine-tune tabs at 2 / 3 and Settings at 5.
        // Drop a restored tab index that no longer exists instead of showing a blank page.
        if (tab !in 0..settingsTab) tab = 0
    }
    var pendingPick by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    val engineStatus by vm.engineStatus.collectAsState()
    val clusterState by vm.clusterState.collectAsState()
    var wasClusterMonitor by remember { mutableStateOf(false) }
    LaunchedEffect(vm.clusterMonitor) {
        if (wasClusterMonitor && !vm.clusterMonitor) tab = 0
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
                scope.launch { snackbarHostState.showSnackbar("已添加 ${model.displayName}") }
            }.onFailure { e ->
                scope.launch { snackbarHostState.showSnackbar("添加失败：${e.message}") }
            }
        }
    }

    val engineImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.importEnginePack(uri) { result ->
            result.onSuccess { spec ->
                scope.launch { snackbarHostState.showSnackbar("已导入引擎 ${spec.displayName}") }
            }.onFailure { e ->
                scope.launch { snackbarHostState.showSnackbar("导入失败：${e.message}") }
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
    BackHandler(enabled = tab != 0 && !showModelSearch && !showApiManager) { tab = 0 }

    LaunchedEffect(vm.redirectToModels) {
        if (vm.redirectToModels) {
            tab = 0
            vm.consumeRedirectToModels()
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
        if (vm.engineLoaded && vm.clusterMasterArgs.isNotEmpty() && !vm.clusterMonitor) tab = 1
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
                            text = if (showModelSearch) Tr.ui("GGUF / mmproj · 下载到 App 私有目录") else when {
                                tab == 1 -> vm.engineLabel
                                clusterSupported && tab == clusterTab -> Tr.ui("手机集群 · 协同推理")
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
                    if (tab == 1 && (vm.clusterMasterArgs.isNotEmpty() || vm.clusterWorkerRunning)) {
                        TextButton(onClick = { vm.stopClusterEngine() }) { Text(Tr.ui("释放集群")) }
                    }
                    when (tab) {
                        0 -> IconButton(onClick = { pickModel() }) {
                            Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "添加模型")
                        }
                        1 -> {
                            IconButton(onClick = { vm.newSession() }) {
                                Icon(painterResource(R.drawable.ic_ms_add), contentDescription = "新对话")
                            }
                            IconButton(onClick = { showSessions = true }) {
                                Icon(painterResource(R.drawable.ic_ms_history), contentDescription = "历史对话")
                            }
                        }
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
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(painterResource(R.drawable.ic_ms_database), contentDescription = null) },
                    label = { Text(Tr.ui("模型")) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(painterResource(R.drawable.ic_ms_forum), contentDescription = null) },
                    label = { Text(Tr.ui("对话")) },
                )
                if (clusterSupported) {
                    NavigationBarItem(
                        selected = tab == clusterTab,
                        onClick = { tab = clusterTab },
                        icon = { Icon(painterResource(R.drawable.ic_ms_hub), contentDescription = null) },
                        label = { Text(Tr.ui("集群")) },
                    )
                }
                NavigationBarItem(
                    selected = tab == settingsTab,
                    onClick = { tab = settingsTab },
                    icon = { Icon(painterResource(R.drawable.ic_ms_settings), contentDescription = null) },
                    label = { Text(Tr.ui("设置")) },
                )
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
                    onOpenSettings = { showApiManager = false; tab = settingsTab },
                )
            } else if (showModelSearch) {
                ModelBrowserScreen(
                    source = com.hornstudio.diskinfer.data.ModelSource.from(vm.settings.modelSource),
                    downloads = vm.downloads,
                    onDownload = { source, repoId, gguf, vision -> vm.startRepoDownload(source, repoId, gguf, vision) },
                )
            } else when {
                tab == 0 -> HomeScreen(
                    models = vm.models.models,
                    selectedModel = vm.currentModel,
                    settings = vm.settings,
                    engineLabel = vm.engineLabel,
                    status = engineStatus,
                    engineMemory = vm.engineMemory,
                    onAddModel = { pickModel() },
                    onAddRemoteModel = {
                        settingsRemoteToken += 1
                        tab = settingsTab
                    },
                    parallelModels = vm.parallelModels,
                    onStartParallel = { vm.startParallel(it) },
                    onOpenParallelConfig = {
                        vm.openParallelConfig(it)
                        tab = clusterTab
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
                    engineReadMiBs = vm.engineDiskReadMiBs,
                    onLoadModel = {
                        if (vm.settings.minimalMode) {
                            // 极简模式：启动独立轻量 Activity，关掉主界面（Compose）并杀掉主进程
                            (context as? MainActivity)?.launchMinimalChat(vm.currentModel, vm.engineSpec)
                        } else {
                            vm.loadModel()
                        }
                    },
                    onUnloadModel = { vm.unloadModel() },
                    onOpenChat = { tab = 1 },
                    onOpenSettings = { tab = settingsTab },
                    onApiCopy = {
                        val port = vm.settings.apiPort
                        val host = if (vm.settings.apiLan) "0.0.0.0" else "127.0.0.1"
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("api", "http://$host:$port/v1"))
                        scope.launch { snackbarHostState.showSnackbar(Tr.t("API 地址已复制")) }
                    },
                )
                tab == 1 -> RunScreen(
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
                clusterSupported && tab == clusterTab -> ClusterScreen(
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
                    onDistributeModel = { host -> vm.distributeCurrentModel(host) },
                    onDistributeShard = { host, split -> vm.distributeShard(host, split) },
                    onStartMaster = { host, port, split, total -> vm.startClusterInference(host, port, split, total) },
                    onStartWorker = { port, split -> vm.startClusterWorker(port, split) },
                    onStopEngine = { vm.stopClusterEngine() },
                )
                tab == settingsTab -> SettingsScreen(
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
                                "缓存已清理：${String.format("%.1f", freed / 1024.0 / 1024.0)} MiB"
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
                )
                else -> Unit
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
                                    text = Tr.ui("${session.messages.size} 条消息"),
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
