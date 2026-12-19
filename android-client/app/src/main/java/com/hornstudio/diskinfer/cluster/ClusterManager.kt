package com.hornstudio.diskinfer.cluster

import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import android.util.Base64
import com.hornstudio.diskinfer.data.GgufShardRange
import com.hornstudio.diskinfer.data.GgufShards
import com.hornstudio.diskinfer.data.PleSplit
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.security.MessageDigest
import kotlin.random.Random

enum class ClusterRole { NONE, MASTER, WORKER }

data class ClusterPeer(
    val id: String,
    val name: String,
    val address: String,
    val port: Int = 3249,
    val role: String = "",
    val online: Boolean = true,
    val freeMemMiB: Int = 0,
    val cores: Int = 0,
    val load: Float = 0f,
    val layers: String = "",
)

data class ClusterSnapshot(
    val role: ClusterRole = ClusterRole.NONE,
    val running: Boolean = false,
    val groupName: String = "",
    val port: Int = 3249,
    val pairingCode: String = "",
    val peers: List<ClusterPeer> = emptyList(),
    val discoveredMasters: List<ClusterPeer> = emptyList(),
    val message: String = "选择主设备创建组，副设备通过配对码加入。",
    val monitor: Boolean = false,
    val transferProgress: Float = 0f,
    val transferMessage: String = "",
    val receivedModelPath: String = "",
    val receivedModelArch: String = "",
    val transferError: String = "",
    val commandAction: String = "",
    val commandPleJson: String = "",
    val receivedPleSlicePath: String = "",
    val commandPort: Int = 3249,
    val commandSplit: Int = 10,
    val commandStart: Int = 0,
    val commandEnd: Int = 10,
    val commandNextHost: String = "",
    val commandNextPort: Int = 0,
    val commandRevision: Long = 0L,
)

/**
 * Control plane for the phone cluster.
 *
 * The inference data plane is intentionally not in this file: it is the
 * diskinfer native cluster mode. This class owns discovery, pairing, role and
 * heartbeat state so the UI can work independently of the native pipeline.
 */
class ClusterManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ClusterSnapshot(pairingCode = newCode()))
    val state: StateFlow<ClusterSnapshot> = _state.asStateFlow()

    private val deviceId: String by lazy {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: UUID.randomUUID().toString()
    }
    private val deviceName: String by lazy {
        (Build.MODEL ?: "Android").ifBlank { "Android" } + "-" + deviceId.take(4)
    }

    private var server: ServerSocket? = null
    private var udp: DatagramSocket? = null
    private var worker: Socket? = null
    private val masterSockets = ConcurrentHashMap<String, PeerConnection>()
    private var jobs = mutableListOf<Job>()
    private var discoveryStarted = false
    var onCommand: ((String, Int, Int, Int, Int, String, Int, JSONObject?) -> Unit)? = null

    data class WorkerPlan(
        val peerId: String,
        val start: Int,
        val end: Int,
        val nextHost: String = "",
        val nextPort: Int = 0,
    )

    init {
        ensureDiscovery(3249)
        jobs += scope.launch {
            while (true) {
                if (_state.value.role == ClusterRole.NONE) discoverDevicesOnce()
                kotlinx.coroutines.delay(10_000)
            }
        }
    }

    private fun ensureDiscovery(port: Int) {
        if (discoveryStarted) return
        discoveryStarted = true
        jobs += scope.launch { runDiscoveryResponder(port) }
    }

    private data class PeerConnection(
        val id: String,
        val name: String,
        val address: String,
        val socket: Socket,
        val freeMemMiB: Int = 0,
        val cores: Int = 0,
        val load: Float = 0f,
    )

    fun updatePairingCode() {
        _state.value = _state.value.copy(pairingCode = newCode())
    }

    fun startMaster(groupName: String, port: Int) {
        stop()
        val code = _state.value.pairingCode.ifBlank { newCode() }
        _state.value = ClusterSnapshot(
            role = ClusterRole.MASTER,
            running = true,
            groupName = groupName.ifBlank { "手机集群" },
            port = port,
            pairingCode = code,
            message = "组已创建：监听 0.0.0.0:$port，配对码 $code；等待副设备连接。",
        )
        jobs += scope.launch { runMasterServer(port, code) }
    }

    fun joinMaster(host: String, port: Int, code: String) {
        if (host.isBlank()) {
            _state.value = _state.value.copy(message = "请填写主设备 IP / 端口")
            return
        }
        stop()
        _state.value = ClusterSnapshot(
            role = ClusterRole.WORKER,
            running = true,
            groupName = "",
            port = port,
            pairingCode = code,
            message = "正在连接 $host:$port…",
        )
        jobs += scope.launch { runWorkerClient(host, port, code) }
    }

    fun discoverMasters() {
        scope.launch { discoverDevicesOnce() }
    }

    private suspend fun discoverDevicesOnce() {
        val found = linkedMapOf<String, ClusterPeer>()
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 500
                val payload = JSONObject()
                    .put("type", "horn-discover")
                    .put("from", deviceId)
                    .put("role", _state.value.role.name.lowercase())
                    .toString().toByteArray()
                val address = InetAddress.getByName("255.255.255.255")
                socket.send(DatagramPacket(payload, payload.size, address, 3249))
                val deadline = System.currentTimeMillis() + 1200
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        socket.receive(p)
                        val obj = JSONObject(String(p.data, 0, p.length))
                        if (obj.optString("type") == "horn-offer") {
                            val id = obj.optString("id")
                            found[id] = ClusterPeer(
                                id = id,
                                name = obj.optString("name", "设备"),
                                address = p.address.hostAddress ?: "",
                                port = obj.optInt("port", 3249),
                                role = obj.optString("role", ""),
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        _state.value = _state.value.copy(
            discoveredMasters = found.values.toList(),
            message = if (found.isEmpty()) "未发现设备；10 秒后自动重试。" else "发现 ${found.size} 台设备",
        )
    }

    fun sendModelToPeer(file: File, hostOverride: String = "", arch: String = "") {
        val peers = masterSockets.values.toList()
        if (peers.isEmpty()) {
            _state.value = _state.value.copy(transferMessage = "没有在线副设备", transferError = "没有在线副设备")
            return
        }
        scope.launch {
            _state.value = _state.value.copy(transferProgress = 0f, transferMessage = "准备分发给 ${peers.size} 台副设备…", transferError = "")
            var failures = 0
            peers.forEachIndexed { index, peer ->
                val host = if (peers.size == 1) hostOverride.takeIf { it.isNotBlank() } ?: peer.address else peer.address
                val port = _state.value.port + 1
                runCatching {
                    Socket().use { data ->
                        data.connect(InetSocketAddress(host, port), 10_000)
                        val out = DataOutputStream(data.getOutputStream())
                        val md = MessageDigest.getInstance("SHA-256")
                        val name = Base64.encodeToString(file.name.toByteArray(), Base64.NO_WRAP)
                        out.writeUTF("HORNFILE2")
                        out.writeLong(file.length())
                        out.writeUTF(name)
                        out.writeUTF(arch)
                        out.flush()
                        FileInputStream(file).use { input ->
                            val buf = ByteArray(1 shl 20)
                            var sent = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                md.update(buf, 0, n)
                                out.write(buf, 0, n)
                                sent += n
                                val one = if (file.length() > 0) sent.toFloat() / file.length() else 1f
                                val p = (index + one) / peers.size
                                _state.value = _state.value.copy(
                                    transferProgress = p.coerceIn(0f, 1f),
                                    transferMessage = "分发给 ${index + 1}/${peers.size} 台：${(one * 100).toInt()}%",
                                )
                            }
                        }
                        out.writeUTF(shaHex(md.digest()))
                        out.flush()
                    }
                }.onFailure {
                    failures++
                    _state.value = _state.value.copy(transferMessage = "第 ${index + 1} 台分发失败：${it.message}")
                }
            }
            if (failures == 0) {
                _state.value = _state.value.copy(
                    transferProgress = 1f,
                    transferMessage = "模型已分发到 ${peers.size} 台副设备：${file.name}",
                    transferError = "",
                )
            }
        }
    }

    fun sendShardToPeer(file: File, split: Int, hostOverride: String = "", arch: String = "") {
        val peers = masterSockets.values.toList()
        if (peers.isEmpty()) {
            _state.value = _state.value.copy(transferMessage = "没有在线副设备", transferError = "没有在线副设备")
            return
        }
        scope.launch {
            _state.value = _state.value.copy(transferProgress = 0f, transferMessage = "正在计算按层分片范围…", transferError = "")
            runCatching {
                val plan = GgufShards.planPrefix(file, split)
                val shardName = file.nameWithoutExtension + "-prefix-$split.gguf"
                val name = Base64.encodeToString(shardName.toByteArray(), Base64.NO_WRAP)
                val totalToSend = plan.header.size + plan.ranges.sumOf { it.length }
                var failures = 0
                peers.forEachIndexed { index, peer ->
                    val host = if (peers.size == 1) hostOverride.takeIf { it.isNotBlank() } ?: peer.address else peer.address
                    val port = _state.value.port + 1
                    runCatching {
                        val md = MessageDigest.getInstance("SHA-256")
                        Socket().use { data ->
                            data.connect(InetSocketAddress(host, port), 10_000)
                            val out = DataOutputStream(data.getOutputStream())
                            out.writeUTF("HORNSHARD2")
                            out.writeLong(plan.totalSize)
                            out.writeUTF(name)
                            out.writeUTF(arch)
                            out.writeInt(plan.header.size)
                            out.write(plan.header)
                            md.update(plan.header)
                            out.writeInt(plan.ranges.size)
                            for (r in plan.ranges) {
                                out.writeLong(r.offset)
                                out.writeLong(r.length)
                            }
                            out.flush()
                            var sent = 0L
                            RandomAccessFile(file, "r").use { raf ->
                                val buf = ByteArray(1 shl 20)
                                for (r in plan.ranges) {
                                    raf.seek(plan.dataStart + r.offset)
                                    var left = r.length
                                    while (left > 0) {
                                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                        if (n < 0) break
                                        md.update(buf, 0, n)
                                        out.write(buf, 0, n)
                                        left -= n
                                        sent += n
                                        val one = if (totalToSend > 0) sent.toFloat() / totalToSend else 1f
                                        val p = (index + one) / peers.size
                                        _state.value = _state.value.copy(
                                            transferProgress = p.coerceIn(0f, 1f),
                                            transferMessage = "分片分发给 ${index + 1}/${peers.size} 台：${(one * 100).toInt()}%",
                                        )
                                    }
                                }
                            }
                            out.writeUTF(shaHex(md.digest()))
                            out.flush()
                        }
                    }.onFailure {
                        failures++
                        _state.value = _state.value.copy(transferMessage = "第 ${index + 1} 台分片失败：${it.message}")
                    }
                }
                if (failures == 0) {
                    _state.value = _state.value.copy(
                        transferProgress = 1f,
                        transferMessage = "按层分片已分发给 ${peers.size} 台：${plan.ranges.size} 个块，${totalToSend / 1024 / 1024} MiB",
                        transferError = "",
                    )
                }
            }.onFailure {
                _state.value = _state.value.copy(transferMessage = "分片分发失败：${it.message}", transferError = it.message ?: "分片分发失败")
            }
        }
    }

    private suspend fun startFileReceiver(port: Int) {
        runCatching {
            ServerSocket().use { ss ->
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", port))
                while (true) {
                    val socket = ss.accept()
                    scope.launch {
                        var target: File? = null
                        runCatching {
                            val inp = DataInputStream(socket.getInputStream())
                            val magic = inp.readUTF()
                            android.util.Log.i("ClusterXfer", "recv magic=$magic")
                            val dir = File(context.filesDir, "cluster-models").apply { mkdirs() }
                            if (magic == "HORNFILE2") {
                                val size = inp.readLong()
                                val name = String(Base64.decode(inp.readUTF(), Base64.NO_WRAP))
                                val arch = inp.readUTF()
                                android.util.Log.i("ClusterXfer", "file size=$size name=$name arch=$arch")
                                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "cluster-model.gguf" }
                                val f = File(dir, safe)
                                target = f
                                if (f.exists()) f.delete()
                                val md = MessageDigest.getInstance("SHA-256")
                                FileOutputStream(f).use { out ->
                                    val buf = ByteArray(1 shl 20)
                                    var got = 0L
                                    while (got < size) {
                                        val want = minOf(buf.size.toLong(), size - got).toInt()
                                        val n = inp.read(buf, 0, want)
                                        if (n < 0) break
                                        md.update(buf, 0, n)
                                        out.write(buf, 0, n)
                                        got += n
                                        val p = if (size > 0) got.toFloat() / size else 1f
                                        _state.value = _state.value.copy(
                                            transferProgress = p.coerceIn(0f, 1f),
                                            transferMessage = "正在接收模型：${(p * 100).toInt()}%",
                                        )
                                    }
                                }
                                val expected = inp.readUTF()
                                val actual = shaHex(md.digest())
                                if (expected != actual) error("完整模型校验失败 expected=$expected actual=$actual")
                                _state.value = _state.value.copy(
                                    transferProgress = 1f,
                                    transferMessage = "模型接收完成：${f.name}",
                                    receivedModelPath = f.absolutePath,
                                    receivedModelArch = arch,
                                    transferError = "",
                                )
                            } else if (magic == "HORNSHARD2") {
                                val totalSize = inp.readLong()
                                val name = String(Base64.decode(inp.readUTF(), Base64.NO_WRAP))
                                val arch = inp.readUTF()
                                val headerLen = inp.readInt()
                                val header = ByteArray(headerLen)
                                inp.readFully(header)
                                val nRanges = inp.readInt()
                                val ranges = ArrayList<Pair<Long, Long>>(nRanges)
                                var toReceive = 0L
                                repeat(nRanges) {
                                    val off = inp.readLong()
                                    val len = inp.readLong()
                                    ranges.add(off to len)
                                    toReceive += len
                                }
                                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "cluster-model.gguf" }
                                val f = File(dir, safe)
                                target = f
                                if (f.exists()) f.delete()
                                val md = MessageDigest.getInstance("SHA-256")
                                md.update(header)
                                RandomAccessFile(f, "rw").use { out ->
                                    out.setLength(totalSize)
                                    out.seek(0)
                                    out.write(header)
                                    val buf = ByteArray(1 shl 20)
                                    var got = 0L
                                    for ((off, len) in ranges) {
                                        out.seek(headerLen.toLong() + off)
                                        var left = len
                                        while (left > 0) {
                                            val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                            if (n < 0) break
                                            md.update(buf, 0, n)
                                            out.write(buf, 0, n)
                                            left -= n
                                            got += n
                                            val p = if (toReceive > 0) got.toFloat() / toReceive else 1f
                                            _state.value = _state.value.copy(
                                                transferProgress = p.coerceIn(0f, 1f),
                                                transferMessage = "正在接收按层分片：${(p * 100).toInt()}%",
                                            )
                                        }
                                    }
                                }
                                val expected = inp.readUTF()
                                val actual = shaHex(md.digest())
                                if (expected != actual) error("分片校验失败 expected=$expected actual=$actual")
                                val isPleSlice = f.name.startsWith("ple-slice-")
                                _state.value = _state.value.copy(
                                    transferProgress = 1f,
                                    transferMessage = when {
                                        isPleSlice -> "PLE 分片接收完成：${f.name}"
                                        else -> "按层分片接收完成：${f.name}"
                                    },
                                    receivedModelPath = if (isPleSlice) "" else f.absolutePath,
                                    receivedPleSlicePath = if (isPleSlice) f.absolutePath else _state.value.receivedPleSlicePath,
                                    receivedModelArch = arch,
                                    transferError = "",
                                )
                            }
                        }.onFailure {
                            android.util.Log.e("ClusterXfer", "receive failed", it)
                            target?.let { f -> runCatching { f.delete() } }
                            _state.value = _state.value.copy(
                                transferMessage = "接收失败：${it.message}",
                                transferError = it.message ?: "接收失败",
                                transferProgress = 0f,
                            )
                        }
                    }
                }
            }
        }.onFailure {
            _state.value = _state.value.copy(transferMessage = "文件接收端口 $port 启动失败：${it.message}", transferError = it.message ?: "文件接收端口启动失败")
        }
    }

    private fun shaHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        runCatching { udp?.close() }
        runCatching { server?.close() }
        runCatching { worker?.close() }
        masterSockets.values.forEach { runCatching { it.socket.close() } }
        masterSockets.clear()
        udp = null
        server = null
        worker = null
        if (_state.value.role != ClusterRole.NONE) {
            _state.value = ClusterSnapshot(
                pairingCode = _state.value.pairingCode,
                message = "协同组已停止。",
            )
        }
        // stop() cancels the current jobs; keep background discovery alive
        discoveryStarted = false
        ensureDiscovery(3249)
        jobs += scope.launch {
            while (true) {
                if (_state.value.role == ClusterRole.NONE) discoverDevicesOnce()
                kotlinx.coroutines.delay(10_000)
            }
        }
    }

    fun sendInferenceCommand(action: String, port: Int, split: Int) {
        val payload = JSONObject()
            .put("type", "command")
            .put("action", action)
            .put("port", port)
            .put("split", split)
            .toString() + "\n"
        android.util.Log.i("ClusterCmd", "send $payload peers=${masterSockets.size}")
        masterSockets.values.forEach { c -> runCatching { c.socket.getOutputStream().write(payload.toByteArray()) } }
        _state.value = _state.value.copy(
            commandAction = action,
            commandPort = port,
            commandSplit = split,
            commandRevision = System.currentTimeMillis(),
        )
    }

    fun sendInferencePlan(
        plans: List<WorkerPlan>,
        masterSplit: Int,
        plePlans: Map<String, JSONObject> = emptyMap(),
    ) {
        plans.forEach { plan ->
            val conn = masterSockets[plan.peerId] ?: return@forEach
            val payload = JSONObject()
                .put("type", "command")
                .put("action", "start")
                .put("port", _state.value.port)
                .put("split", masterSplit)
                .put("start", plan.start)
                .put("end", plan.end)
                .put("nextHost", plan.nextHost)
                .put("nextPort", plan.nextPort)
            plePlans[plan.peerId]?.let { payload.put("ple", it) }
            val payloadText = payload.toString() + "\n"
            runCatching { conn.socket.getOutputStream().write(payloadText.toByteArray()) }
        }
        _state.value = _state.value.copy(
            commandAction = "start",
            commandSplit = masterSplit,
            commandRevision = System.currentTimeMillis(),
        )
    }

    /**
     * Sends one PLE row-range slice to a single peer through the existing
     * HORNSHARD2 sparse-shard channel. The slice is the original PLE-only GGUF
     * header plus only the rows owned by that device, so the receiver can
     * materialise a sparse copy without touching the rest of the table.
     * Returns the number of payload bytes written.
     */
    suspend fun sendPleSliceAwait(
        source: File,
        layout: PleSplit.Layout,
        index: Int,
        count: Int,
        peerId: String,
        arch: String = "",
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            require(index in 0 until count) { "PLE 分片序号越界：$index/$count" }
            val conn = masterSockets[peerId] ?: error("副设备不在线")
            val rows = layout.rowsOf(index, count)
            val rowCount = rows.last - rows.first + 1
            require(rowCount > 0) { "PLE 分片行范围为空（PLE 行数 ${layout.totalRows}，设备数 $count）" }
            val tensorOffset = layout.dataOffset - layout.headerLen
            val rangeOffset = tensorOffset + rows.first * layout.rowBytes
            val rangeLength = rowCount * layout.rowBytes
            val header = ByteArray(layout.headerLen)
            RandomAccessFile(source, "r").use { raf ->
                raf.seek(0)
                raf.readFully(header)
            }
            val shardName = "ple-slice-$index-of-$count.gguf"
            val name = Base64.encodeToString(shardName.toByteArray(), Base64.NO_WRAP)
            val md = MessageDigest.getInstance("SHA-256")
            Socket().use { data ->
                data.connect(InetSocketAddress(conn.address, _state.value.port + 1), 10_000)
                val out = DataOutputStream(data.getOutputStream())
                out.writeUTF("HORNSHARD2")
                out.writeLong(layout.totalSize)
                out.writeUTF(name)
                out.writeUTF(arch)
                out.writeInt(header.size)
                out.write(header)
                md.update(header)
                out.writeInt(1)
                out.writeLong(rangeOffset)
                out.writeLong(rangeLength)
                out.flush()
                var sent = 0L
                RandomAccessFile(source, "r").use { raf ->
                    raf.seek(layout.dataOffset + rows.first * layout.rowBytes)
                    val buf = ByteArray(1 shl 20)
                    var left = rangeLength
                    while (left > 0) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) error("PLE 分片源文件读取不完整")
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        left -= n
                        sent += n
                        if (sent % (8L * 1024 * 1024) <= buf.size) {
                            _state.value = _state.value.copy(
                                transferProgress = if (rangeLength > 0) (sent.toFloat() / rangeLength).coerceIn(0f, 1f) else 1f,
                                transferMessage = "正在发送 PLE 分片 ${index + 1}/$count：${(sent * 100 / rangeLength.coerceAtLeast(1))}%",
                            )
                        }
                    }
                }
                out.writeUTF(shaHex(md.digest()))
                out.flush()
            }
            _state.value = _state.value.copy(
                transferProgress = 1f,
                transferMessage = "PLE 分片已发送：$shardName",
                transferError = "",
            )
            rangeLength
        }
    }

    private suspend fun runMasterServer(port: Int, code: String) {
        runCatching {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            server = ss
            while (true) {
                val socket = ss.accept()
                scope.launch { handleJoin(socket, code) }
            }
        }.onFailure {
            _state.value = _state.value.copy(message = "监听 $port 失败：${it.message}")
        }
    }

    private fun handleJoin(socket: Socket, code: String) {
        runCatching {
            socket.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val line = reader.readLine() ?: return
            val join = JSONObject(line)
            if (join.optString("type") != "join") return
            val joinCode = join.optString("code")
        if (joinCode != code && !(joinCode.isBlank() && join.optBoolean("noCode", false))) {
                socket.getOutputStream().write("{\"type\":\"reject\",\"reason\":\"配对码错误\"}\n".toByteArray())
                socket.close()
                return
            }
            val peerId = join.optString("id")
            val peerName = join.optString("name", "副设备")
            val address = socket.inetAddress.hostAddress ?: ""
            val conn = PeerConnection(peerId, peerName, address, socket,
                join.optInt("freeMem", 0), join.optInt("cores", 0), join.optDouble("load", 0.0).toFloat())
            masterSockets[peerId] = conn
            val welcome = JSONObject()
                .put("type", "welcome")
                .put("group", _state.value.groupName)
                .put("port", _state.value.port)
                .put("filePort", _state.value.port + 1)
                .toString() + "\n"
            socket.getOutputStream().write(welcome.toByteArray())
            publishPeers()
            socket.soTimeout = 0
            while (true) {
                val hb = reader.readLine() ?: break
                val obj = JSONObject(hb)
                if (obj.optString("type") == "heartbeat") {
                    val name = obj.optString("name", peerName)
                    // keep online in UI; native pipeline will use the same socket later
                    masterSockets[peerId] = conn.copy(
                        name = name,
                        freeMemMiB = obj.optInt("freeMem", conn.freeMemMiB),
                        cores = obj.optInt("cores", conn.cores),
                        load = obj.optDouble("load", conn.load.toDouble()).toFloat(),
                    )
                    publishPeers()
                }
            }
        }.onFailure {
        }.also {
            runCatching { socket.close() }
        }
    }

    private fun publishPeers() {
        val peers = masterSockets.values.map {
            ClusterPeer(it.id, it.name, it.address, online = true, freeMemMiB = it.freeMemMiB, cores = it.cores, load = it.load)
        }
        _state.value = _state.value.copy(
            peers = peers,
            message = if (peers.isEmpty()) "等待副设备连接…" else "${peers.size} 台副设备在线",
        )
        val update = JSONObject()
            .put("type", "group")
            .put("peers", org.json.JSONArray(peers.map { p -> JSONObject().put("id", p.id).put("name", p.name) }))
            .toString() + "\n"
        masterSockets.values.forEach { c ->
            runCatching { c.socket.getOutputStream().write(update.toByteArray()) }
        }
    }

    private suspend fun runDiscoveryResponder(port: Int) {
        runCatching {
            val socket = DatagramSocket(null)
            socket.reuseAddress = true
            socket.broadcast = true
            socket.bind(InetSocketAddress(3249))
            udp = socket
            val buf = ByteArray(2048)
            while (true) {
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                val obj = runCatching { JSONObject(String(packet.data, 0, packet.length)) }.getOrNull() ?: continue
                if (obj.optString("type") != "horn-discover") continue
                val offer = JSONObject()
                    .put("type", "horn-offer")
                    .put("id", deviceId)
                    .put("name", deviceName)
                    .put("port", _state.value.port)
                    .put("role", _state.value.role.name.lowercase())
                    .toString().toByteArray()
                socket.send(DatagramPacket(offer, offer.size, packet.address, packet.port))
            }
        }
    }

    private fun signalWorkerStop() {
        _state.value = _state.value.copy(
            commandAction = "stop",
            commandRevision = System.currentTimeMillis(),
            message = "主设备已断开，退出监视器",
        )
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            onCommand?.invoke("stop", _state.value.commandPort, _state.value.commandSplit, 0, 0, "", 0, null)
        }
    }

    private suspend fun runWorkerClient(host: String, port: Int, code: String) {
        runCatching {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), 10_000)
            worker = socket
            val out = socket.getOutputStream()
            val join = JSONObject()
                .put("type", "join")
                .put("code", code)
                .put("noCode", code.isBlank())
                .put("id", deviceId)
                .put("name", deviceName)
                .put("freeMem", freeMemMiB())
                .put("cores", Runtime.getRuntime().availableProcessors())
                .put("load", loadAvg())
                .toString() + "\n"
            out.write(join.toByteArray())
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val first = reader.readLine() ?: error("主设备没有响应")
            val welcome = JSONObject(first)
            if (welcome.optString("type") != "welcome") {
                error(welcome.optString("reason", "加入失败"))
            }
            _state.value = _state.value.copy(
                groupName = welcome.optString("group", "手机集群"),
                message = "已加入 ${welcome.optString("group", "手机集群")}；等待主设备开始推理。",
            )
            val filePort = welcome.optInt("filePort", port + 1)
            jobs += scope.launch { startFileReceiver(filePort) }
            var lastHb = 0L
            while (true) {
                val line = reader.readLine() ?: break
                val obj = JSONObject(line)
                if (obj.optString("type") == "command") {
                    android.util.Log.i("ClusterCmd", "recv $line")
                    val action = obj.optString("action")
                    val cp = obj.optInt("port", _state.value.commandPort)
                    val cs = obj.optInt("split", _state.value.commandSplit)
                    val cst = obj.optInt("start", 0)
                    val cen = obj.optInt("end", cs)
                    val nh = obj.optString("nextHost", "")
                    val np = obj.optInt("nextPort", 0)
                    val ple = obj.optJSONObject("ple")
                    _state.value = _state.value.copy(
                        commandAction = action,
                        commandPleJson = ple?.toString() ?: "",
                        commandPort = cp,
                        commandSplit = cs,
                        commandStart = cst,
                        commandEnd = cen,
                        commandNextHost = nh,
                        commandNextPort = np,
                        commandRevision = System.currentTimeMillis(),
                    )
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                        onCommand?.invoke(action, cp, cs, cst, cen, nh, np, ple)
                    }
                } else if (obj.optString("type") == "group") {
                    // native monitor will consume this later
                }
                val now = System.currentTimeMillis()
                if (now - lastHb > 2000) {
                    lastHb = now
                    val hb = JSONObject()
                        .put("type", "heartbeat")
                        .put("name", deviceName)
                        .put("freeMem", freeMemMiB())
                        .put("cores", Runtime.getRuntime().availableProcessors())
                        .put("load", loadAvg())
                        .toString() + "\n"
                    runCatching { out.write(hb.toByteArray()) }
                }
            }
        }.onFailure {
            _state.value = ClusterSnapshot(
                pairingCode = _state.value.pairingCode,
                message = "加入失败：${it.message}",
            )
        }
        signalWorkerStop()
    }

    private fun loadAvg(): Float = runCatching {
        java.io.File("/proc/loadavg").readText().trim().split(" ").firstOrNull()?.toFloatOrNull() ?: 0f
    }.getOrDefault(0f)

    private fun freeMemMiB(): Int = runCatching {
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        (info.availMem / 1024 / 1024).toInt()
    }.getOrDefault(0)

    private fun newCode(): String = "%06d".format(Random.nextInt(1_000_000))
}
