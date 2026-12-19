package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hornstudio.diskinfer.cluster.ClusterPeer
import com.hornstudio.diskinfer.cluster.ClusterRole
import com.hornstudio.diskinfer.cluster.ClusterSnapshot

@Composable
fun ClusterScreen(
    snapshot: ClusterSnapshot,
    onStart: (String, String) -> Unit,
    onJoin: (String, String, String) -> Unit,
    onDiscover: () -> Unit,
    onStop: () -> Unit,
    onRotateCode: () -> Unit,
    currentModelName: String = "",
    clusterMessage: String = "",
    workerRunning: Boolean = false,
    workerLayer: Int = -1,
    workerTokens: Int = 0,
    engineLoaded: Boolean = false,
    localFreeMiB: Int = 0,
    transferProgress: Float = 0f,
    transferMessage: String = "",
    pleSplitEnabled: Boolean = false,
    onPleSplitChange: (Boolean) -> Unit = {},
    clusterPleMessage: String = "",
    onDistributeModel: (String) -> Unit = {},
    onDistributeShard: (String, String) -> Unit = { _, _ -> },
    onStartMaster: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    onStartWorker: (String, String) -> Unit = { _, _ -> },
    onStopEngine: () -> Unit = {},
) {
    val clusterPrefs = LocalContext.current.getSharedPreferences("horn_cluster", android.content.Context.MODE_PRIVATE)
    var isMaster by remember { mutableStateOf(true) }
    var groupName by remember { mutableStateOf(clusterPrefs.getString("group_name", "我的手机集群") ?: "我的手机集群") }
    var port by remember { mutableStateOf(clusterPrefs.getString("control_port", "3249") ?: "3249") }
    var joinHost by remember { mutableStateOf(clusterPrefs.getString("join_host", "") ?: "") }
    var joinPort by remember { mutableStateOf(clusterPrefs.getString("join_port", "3249") ?: "3249") }
    var joinCode by remember { mutableStateOf(clusterPrefs.getString("join_code", "") ?: "") }
    var enginePort by remember { mutableStateOf(clusterPrefs.getString("engine_port", "3249") ?: "3249") }
    var split by remember { mutableStateOf(clusterPrefs.getString("split", "10") ?: "10") }
    var totalLayers by remember { mutableStateOf(clusterPrefs.getString("total_layers", "24") ?: "24") }
    val running = snapshot.running
    val peerHost = snapshot.peers.firstOrNull()?.address ?: ""
    var engineHost by remember(peerHost) {
        mutableStateOf(clusterPrefs.getString("engine_host", peerHost) ?: peerHost)
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.padding(20.dp)) {
                    Text(Tr.ui("手机集群"), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        Tr.ui("主设备负责聊天、采样和模型分发；副设备只执行分配到的层，并进入监视器状态。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = isMaster,
                    enabled = !running,
                    onClick = { isMaster = true },
                    label = { Text(Tr.ui("主设备")) },
                )
                FilterChip(
                    selected = !isMaster,
                    enabled = !running,
                    onClick = { isMaster = false },
                    label = { Text(Tr.ui("副设备")) },
                )
            }
        }
        if (isMaster) {
            item { SectionHeader("创建协同组", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_hub) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = groupName,
                            onValueChange = { groupName = it },
                            label = { Text(Tr.ui("组名")) },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = { port = it.filter { c -> c.isDigit() } },
                            label = { Text(Tr.ui("TCP 端口（默认 3249）")) },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(Tr.ui("配对码"), style = MaterialTheme.typography.labelMedium)
                                Text(
                                    snapshot.pairingCode.ifBlank { "------" },
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            OutlinedButton(onClick = onRotateCode, enabled = !running) { Text(Tr.ui("换一个")) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !running && port.isNotBlank(),
                                onClick = {
                                    clusterPrefs.edit().putString("group_name", groupName).putString("control_port", port).apply()
                                    onStart(groupName, port)
                                },
                            ) { Text(if (running) Tr.ui("组网中…") else Tr.ui("创建设备组")) }
                            OutlinedButton(enabled = running, onClick = onStop) { Text(Tr.ui("停止组网")) }
                        }
                    }
                }
            }
            item { SectionHeader("在线设备", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_analytics) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp)) {
                        Text(
                            if (running) Tr.ui("设备发现：UDP 3249 广播；副设备使用配对码加入。")
                            else Tr.ui("组网后在这里显示在线副设备。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        if (snapshot.peers.isEmpty()) {
                            Text(Tr.ui("0 台副设备在线"), style = MaterialTheme.typography.labelLarge)
                        } else {
                            val onlinePeers = snapshot.peers.filter { it.online }
                            val total = totalLayers.toIntOrNull()?.coerceIn(1, 200) ?: 24
                            val weights = onlinePeers.map { p ->
                                (p.freeMemMiB + 256.0 * p.cores).coerceAtLeast(1.0) / (1.0 + p.load)
                            }
                            var cursor = 0
                            snapshot.peers.forEach { peer ->
                                val idx = onlinePeers.indexOf(peer)
                                val rec = if (idx >= 0 && weights.isNotEmpty()) {
                                    val share = weights[idx] / weights.sum().coerceAtLeast(1.0)
                                    val count = (total * share).toInt().coerceAtLeast(1)
                                    val end = (cursor + count - 1).coerceAtMost(total - 2)
                                    val text = "自动建议层：$cursor..$end"
                                    cursor = end + 1
                                    text
                                } else ""
                                PeerRow(peer, rec)
                            }
                        }
                        if (snapshot.discoveredMasters.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(Tr.ui("自动发现（10 秒刷新）"), style = MaterialTheme.typography.labelSmall)
                            snapshot.discoveredMasters.forEach { m ->
                                val role = when (m.role) { "master" -> "主设备"; "worker" -> "从设备"; else -> "设备" }
                                Text("$role · ${m.name} · ${m.address}:${m.port}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 3.dp))
                            }
                        }
                    }
                }
            }
            item { SectionHeader("协同推理", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_bolt) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(Tr.ui(Tr.f("本机模型：%s", currentModelName.ifBlank { Tr.t("未选择") })), style = MaterialTheme.typography.bodyMedium)
                        Text(Tr.ui("主设备负责后半段层、采样和聊天；副设备必须先在另一台设备启动。"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(engineHost, { engineHost = it }, label = { Text(Tr.ui("副设备 IP")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(enginePort, { enginePort = it.filter { c -> c.isDigit() } }, label = { Text(Tr.ui("协同端口（默认 3249）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(split, { split = it.filter { c -> c.isDigit() } }, label = { Text(Tr.ui("副设备层数分界（0..n-1）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(totalLayers, { totalLayers = it.filter { c -> c.isDigit() } }, label = { Text(Tr.ui("总层数")) }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = {
                                val total = totalLayers.toIntOrNull()?.coerceIn(1, 200) ?: 24
                                val peerFree = snapshot.peers.firstOrNull()?.freeMemMiB ?: 0
                                val free = (localFreeMiB + peerFree).coerceAtLeast(1)
                                val peer = snapshot.peers.firstOrNull()
                                val localWeight = localFreeMiB + 256.0 * 4
                                val workerWeight = peerFree + 256.0 * (peer?.cores ?: 4) * (1.0 / (1.0 + (peer?.load ?: 0f)))
                                val workerShare = if (localWeight + workerWeight <= 0.0) 0.5 else workerWeight / (localWeight + workerWeight)
                                split = ((total * workerShare).toInt() - 1).coerceIn(0, total - 1).toString()
                            }) { Text(Tr.ui("自动分界")) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = engineHost.isNotBlank() && currentModelName.isNotBlank(),
                                onClick = {
                                    clusterPrefs.edit()
                                        .putString("engine_host", engineHost)
                                        .putString("engine_port", enginePort)
                                        .putString("split", split)
                                        .putString("total_layers", totalLayers)
                                        .apply()
                                    onStartMaster(engineHost, enginePort, split, totalLayers)
                                },
                            ) { Text(if (engineLoaded) Tr.ui("重新加载") else Tr.ui("开始协同推理")) }
                            OutlinedButton(onClick = onStopEngine) { Text(Tr.ui("释放集群")) }
                        }
                        OutlinedButton(onClick = { onDistributeModel(engineHost) }, modifier = Modifier.fillMaxWidth()) {
                            Text(Tr.ui("分发完整模型到副设备"))
                        }
                        OutlinedButton(onClick = { onDistributeShard(engineHost, split) }, modifier = Modifier.fillMaxWidth()) {
                            Text(Tr.ui(Tr.f("按层分片分发（0..%s）", split)))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = pleSplitEnabled,
                                onCheckedChange = onPleSplitChange,
                                enabled = !engineLoaded,
                            )
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(Tr.ui("PLE 词表拆分到多设备"), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    Tr.ui("把 PLE 词表按行均分给集群里的每台设备：每台只存自己那份，推理时缺行走局域网取。需要每台设备都已有完整模型。"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (clusterPleMessage.isNotBlank()) {
                            Text(clusterPleMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        if (transferProgress > 0f) {
                            LinearProgressIndicator(progress = { transferProgress }, modifier = Modifier.fillMaxWidth())
                        }
                        if (transferMessage.isNotBlank()) Text(transferMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        if (clusterMessage.isNotBlank()) Text(clusterMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        } else {
            item { SectionHeader("加入协同组", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_hub) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = joinHost,
                            onValueChange = { joinHost = it },
                            label = { Text(Tr.ui("主设备 IP")) },
                            placeholder = { Text("192.168.1.x") },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = joinPort,
                            onValueChange = { joinPort = it.filter { c -> c.isDigit() } },
                            label = { Text(Tr.ui("端口")) },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = joinCode,
                            onValueChange = { joinCode = it.filter { c -> c.isDigit() }.take(6) },
                            label = { Text(Tr.ui("配对码（UDP 发现可留空）")) },
                            singleLine = true,
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !running && joinHost.isNotBlank(),
                                onClick = {
                                    clusterPrefs.edit()
                                        .putString("join_host", joinHost)
                                        .putString("join_port", joinPort)
                                        .putString("join_code", joinCode)
                                        .apply()
                                    onJoin(joinHost, joinPort, joinCode)
                                },
                            ) { Text(if (running) Tr.ui("连接中…") else Tr.ui("加入协同组")) }
                            OutlinedButton(enabled = !running, onClick = onDiscover) { Text(Tr.ui("UDP 发现")) }
                            OutlinedButton(enabled = running, onClick = onStop) { Text(Tr.ui("退出")) }
                        }
                        if (snapshot.discoveredMasters.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(Tr.ui("自动发现的设备（10 秒刷新，点击直连）"), style = MaterialTheme.typography.labelSmall)
                            snapshot.discoveredMasters.forEach { m ->
                                val role = when (m.role) {
                                    "master" -> "主设备"
                                    "worker" -> "从设备"
                                    else -> "设备"
                                }
                                Text(
                                    "$role · ${m.name} · ${m.address}:${m.port}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            joinHost = m.address
                                            joinPort = m.port.toString()
                                        }
                                        .padding(vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
            item { SectionHeader("等待主设备调度", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_bolt) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(Tr.ui(Tr.f("本机模型：%s", currentModelName.ifBlank { Tr.t("未选择") })), style = MaterialTheme.typography.bodyMedium)
                        Text(Tr.ui("副设备不需要启动引擎或分发模型；主设备点“开始协同推理”后会自动拉起本机 worker，并强制进入监视器。"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(Tr.ui(Tr.f("监听端口由主设备下发，当前记录：%s", enginePort)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (clusterMessage.isNotBlank()) Text(clusterMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            item { SectionHeader("监视器", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_analytics) }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Column(Modifier.padding(20.dp)) {
                        Text(Tr.ui("副设备状态"), style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (workerRunning) Tr.ui("监听中 · 主设备未连接 / 推理中") else Tr.ui("未启动"),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(Tr.ui(Tr.f("当前层：%s  ·  已生成 token：%s", if (workerLayer >= 0) workerLayer.toString() else "—", workerTokens)))
                        Spacer(Modifier.height(6.dp))
                        Text(
                            Tr.ui("聊天、取消和卸载只允许主设备操作。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(snapshot.message, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        item { SectionHeader("并行模型", iconRes = com.hornstudio.diskinfer.R.drawable.ic_ms_storage) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.padding(20.dp)) {
                    Text(Tr.ui("还没有并行模型"), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        Tr.ui("选择一台有完整 GGUF 的设备，自动按设备状态拆分并分发；完成后模型卡会带「并行」标签，设备在线时变绿。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PeerRow(peer: ClusterPeer, recommended: String = "") {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(peer.name, style = MaterialTheme.typography.bodyMedium)
            Text(peer.address, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(Tr.ui(Tr.f("内存 %s MiB · CPU %s 核 · 负载 %.2f", peer.freeMemMiB, peer.cores, peer.load)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (recommended.isNotBlank()) Text(recommended, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            if (peer.online) Tr.ui("在线") else Tr.ui("离线"),
            style = MaterialTheme.typography.labelSmall,
            color = if (peer.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
