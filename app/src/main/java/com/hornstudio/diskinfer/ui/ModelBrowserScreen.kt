package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.DownloadItem
import com.hornstudio.diskinfer.data.ModelCatalog
import com.hornstudio.diskinfer.data.ModelSource
import com.hornstudio.diskinfer.data.iconKeyFor
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.data.RemoteModel
import com.hornstudio.diskinfer.data.RepoDetail
import com.hornstudio.diskinfer.data.RepoFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ModelBrowserScreen(
    source: ModelSource,
    downloads: List<DownloadItem>,
    onDownload: (ModelSource, String, RepoFile?, RepoFile?) -> Unit,
    onOpenRepo: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(0) }
    Column(modifier = modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(Tr.ui("模型库")) })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text(Tr.ui("下载详情")) })
        }
        if (tab == 0) {
            ModelLibraryTab(source = source, onDownload = onDownload)
        } else {
            DownloadsTab(downloads = downloads)
        }
    }
}

@Composable
private fun ModelLibraryTab(
    source: ModelSource,
    onDownload: (ModelSource, String, RepoFile?, RepoFile?) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<RemoteModel>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var repoId by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<RepoDetail?>(null) }
    var detailLoading by remember { mutableStateOf(false) }
    var selectedGguf by remember { mutableStateOf<RepoFile?>(null) }
    var selectedVision by remember { mutableStateOf<RepoFile?>(null) }
    var refresh by remember { mutableStateOf(0) }

    LaunchedEffect(source, query, refresh) {
        if (repoId != null) return@LaunchedEffect
        loading = true
        error = ""
        models = emptyList()
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (query.isBlank()) ModelCatalog.recommended(source)
                else ModelCatalog.search(source, query)
            }
        }
        models = result.getOrDefault(emptyList())
        if (result.isFailure) error = result.exceptionOrNull()?.message ?: "网络请求失败"
        loading = false
    }

    LaunchedEffect(source, repoId) {
        val id = repoId ?: return@LaunchedEffect
        detailLoading = true
        detail = null
        val result = withContext(Dispatchers.IO) { runCatching { ModelCatalog.repo(source, id) } }
        detail = result.getOrNull()
        selectedGguf = detail?.ggufFiles?.firstOrNull()
        selectedVision = null
        detailLoading = false
    }

    if (repoId != null) {
        val d = detail
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { repoId = null; detail = null }) { Text(Tr.ui("← 返回")) }
                Text(
                    text = repoId!!,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (detailLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                return@Column
            }
            if (d == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(Tr.ui("无法读取仓库文件（可能被网络限制或仓库不存在）"))
                }
                return@Column
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(
                        Tr.ui("选择量化文件（只显示 GGUF）"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (d.ggufFiles.isEmpty()) {
                    item { Text(Tr.ui("这个仓库没有可下载的 GGUF 文件"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                } else {
                    items(d.ggufFiles, key = { it.path }) { f ->
                        FileRow(
                            file = f,
                            selected = selectedGguf?.path == f.path,
                            onClick = { selectedGguf = f },
                        )
                    }
                }
                if (d.visionFiles.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            Tr.ui("视觉塔（可选，mmproj）"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    item {
                        FileRow(
                            file = RepoFile("不使用视觉塔", 0),
                            selected = selectedVision == null,
                            onClick = { selectedVision = null },
                            label = "不使用视觉塔",
                        )
                    }
                    items(d.visionFiles, key = { "v:${it.path}" }) { f ->
                        FileRow(
                            file = f,
                            selected = selectedVision?.path == f.path,
                            onClick = { selectedVision = f },
                        )
                    }
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            onDownload(source, repoId!!, selectedGguf, selectedVision)
                        },
                        enabled = selectedGguf != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(Tr.ui("下载到 App 私有目录"))
                    }
                    Text(
                        Tr.ui("下载完成后自动加入模型库") + if (selectedVision != null) Tr.ui("，并关联视觉塔。") else "。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text(Tr.ui("搜索 GGUF / 输入 org/name 直接打开仓库")) },
                singleLine = true,
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (query.contains('/')) {
                        repoId = query.trim()
                    } else {
                        refresh++
                    }
                },
            ) { Text(Tr.ui("搜索")) }
        }
        Text(
            text = Tr.ui(Tr.f("来源：%s · 只显示 GGUF", source.label)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (error.isNotBlank()) {
            Text(
                error,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (models.isEmpty() && !loading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = if (query.isBlank()) {
                        Tr.ui("暂无推荐数据，试试搜索关键词。")
                    } else {
                        Tr.ui("没有找到 GGUF 模型，试试别的关键词。")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(
                        text = if (query.isBlank()) Tr.ui("推荐榜") else Tr.ui("搜索结果"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(models, key = { it.id }) { m ->
                    Card(
                        onClick = { repoId = m.id },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        shape = MaterialTheme.shapes.large,
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            BrandIcon(iconKey = iconKeyFor("", m.id), fallback = m.name, size = 36.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    m.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    m.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (m.looksLikeGguf) {
                                        Surface(
                                            shape = MaterialTheme.shapes.small,
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                        ) {
                                            Text(
                                                "GGUF",
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                            )
                                        }
                                    }
                                    if (m.pipeline.isNotBlank()) {
                                        Text(
                                            m.pipeline,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                if (m.downloads > 0 || m.likes > 0) {
                                    Text(
                                        "↓ ${abbrev(m.downloads)}   ♥ ${abbrev(m.likes.toLong())}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRow(
    file: RepoFile,
    selected: Boolean,
    onClick: () -> Unit,
    label: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(
                text = label ?: file.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (label == null && file.path != file.name) {
                Text(
                    file.path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val parts = ArrayList<String>()
            if (file.quant != null) parts.add(file.quant!!)
            if (file.size > 0) parts.add(ModelsRepository.formatSize(file.size))
            if (parts.isNotEmpty()) {
                Text(
                    parts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DownloadsTab(downloads: List<DownloadItem>) {
    if (downloads.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(Tr.ui("还没有下载任务"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(downloads, key = { it.id }) { d ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = MaterialTheme.shapes.medium,
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(d.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    val fraction = if (d.totalBytes > 0) (d.doneBytes.toFloat() / d.totalBytes).coerceIn(0f, 1f) else 0f
                    if (d.state == "下载中" || d.state == "等待中") {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        text = buildString {
                            append(d.state)
                            if (d.totalBytes > 0) append(" · ${ModelsRepository.formatSize(d.doneBytes)} / ${ModelsRepository.formatSize(d.totalBytes)}")
                            if (d.error.isNotBlank()) append(" · ${d.error}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(d.repoId, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun abbrev(n: Long): String = when {
    n >= 1_000_000 -> String.format("%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format("%.1fK", n / 1_000.0)
    else -> n.toString()
}
