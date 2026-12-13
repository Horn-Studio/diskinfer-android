package com.hornstudio.diskinfer.cluster

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.hornstudio.diskinfer.data.GgufShardPlan
import com.hornstudio.diskinfer.data.GgufShardRange
import com.hornstudio.diskinfer.data.GgufShards
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

enum class ClusterRole { NONE, MASTER, WORKER }

/**
 * Wire constants for the negotiated multi-connection chunked transfer.
 *
 * The chunked path is only used when both peers advertise [CAPABILITY] in the
 * join/welcome JSON. Peers that do not advertise it (Windows builds and old
 * Android builds) keep using the legacy single-socket HORNFILE2/HORNSHARD2
 * frames and never see any of these magics.
 */
object ClusterTransferProtocol {
    /** Capability token exchanged in the join and welcome JSON ("xfer" array). */
    const val CAPABILITY = "chunked-v1"

    /** Prelude frame: registers the transfer id, expected SHA-256 and layout. */
    const val MAGIC_PLAN = "HORNPLAN3"

    /** Whole-model chunk: chunk header followed by [length] payload bytes. */
    const val MAGIC_FILE_CHUNK = "HORNFILE3"

    /** Layer-shard chunk: chunk header followed by [length] payload bytes. */
    const val MAGIC_SHARD_CHUNK = "HORNSHARD3"

    /** Commit frame: every chunk was sent, the receiver verifies and publishes. */
    const val MAGIC_DONE = "HORNDONE3"

    /** Abort frame: the sender failed, the receiver deletes the partial file. */
    const val MAGIC_ABORT = "HORNABORT3"

    /** Receiver answer for prelude/commit/abort: magic + int status + UTF message. */
    const val MAGIC_ACK = "HORNACK3"

    const val KIND_MODEL = 0
    const val KIND_SHARD = 1

    const val STATUS_OK = 0
    const val STATUS_ERROR = 1
}

/**
 * Tunables for the parallel chunked transfer.
 *
 * [connections] is how many concurrent TCP connections a sender opens per
 * peer (also capped by the peer's advertised xferConns); [chunkSize] is the
 * payload chunk size in bytes. A future settings UI can persist these through
 * [ClusterManager.transferConfig] without changing the protocol.
 */
data class ClusterTransferConfig(
    val connections: Int = DEFAULT_CONNECTIONS,
    val chunkSize: Long = DEFAULT_CHUNK_SIZE,
) {
    fun sanitized(): ClusterTransferConfig = ClusterTransferConfig(
        connections = connections.coerceIn(MIN_CONNECTIONS, MAX_CONNECTIONS),
        chunkSize = chunkSize.coerceIn(MIN_CHUNK_SIZE, MAX_CHUNK_SIZE),
    )

    companion object {
        const val DEFAULT_CONNECTIONS = 4
        const val MAX_CONNECTIONS = 4
        const val MIN_CONNECTIONS = 1
        const val DEFAULT_CHUNK_SIZE = 8L * 1024L * 1024L
        const val MIN_CHUNK_SIZE = 256L * 1024L
        const val MAX_CHUNK_SIZE = 64L * 1024L * 1024L
    }
}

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
 *
 * Model / layer-shard distribution has two data paths on the file port
 * (control port + 1):
 *  - legacy single-socket HORNFILE2 / HORNSHARD2 (kept byte-for-byte for
 *    Windows and old Android peers, which never advertise [ClusterTransferProtocol.CAPABILITY]);
 *  - negotiated multi-connection chunked HORNPLAN3 / HORNFILE3 / HORNSHARD3 /
 *    HORNDONE3 with a receiver-side SHA-256 check before publishing.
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
    private val jobs = java.util.Collections.synchronizedList(mutableListOf<Job>())
    private var discoveryStarted = false
    var onCommand: ((String, Int, Int, Int, Int, String, Int, org.json.JSONObject?) -> Unit)? = null

    /**
     * Chunked-transfer tunables. Public so a settings screen can map them to
     * persisted prefs later; nothing wires them to the UI yet.
     */
    var transferConfig: ClusterTransferConfig = ClusterTransferConfig()

    private val transferConfigNow: ClusterTransferConfig
        get() = transferConfig.sanitized()

    /** Set from the master's welcome frame on a worker; gates the chunked receiver. */
    @Volatile
    private var remoteChunkedV1 = false

    /** File data-plane listener (worker side), closed explicitly on [stop]. */
    @Volatile
    private var fileServer: ServerSocket? = null
    private val fileDataSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val incomingTransfers = ConcurrentHashMap<String, IncomingTransfer>()
    private val progressLock = Any()
    private var lastProgressEmitAt = 0L
    @Volatile
    private var transferReaper: Job? = null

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
        val xfer: List<String> = emptyList(),
        val xferConns: Int = ClusterTransferConfig.DEFAULT_CONNECTIONS,
    ) {
        fun chunkedV1(): Boolean = xfer.contains(ClusterTransferProtocol.CAPABILITY)

        val effectiveXferConns: Int
            get() = xferConns.coerceIn(ClusterTransferConfig.MIN_CONNECTIONS, ClusterTransferConfig.MAX_CONNECTIONS)
    }

    /**
     * The chunked path is used only when the peer advertised the capability
     * (master side: in its join frame) and we really are talking to that peer.
     * With a host override pointing somewhere else the capability is unknown,
     * so the legacy path is kept.
     */
    private fun PeerConnection.negotiatedChunked(host: String): Boolean =
        chunkedV1() && host.equals(address, ignoreCase = true)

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
        remoteChunkedV1 = false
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
        if (!file.isFile) {
            _state.value = _state.value.copy(transferMessage = "模型文件不存在：${file.path}", transferError = "模型文件不存在")
            return
        }
        scope.launch {
            _state.value = _state.value.copy(transferProgress = 0f, transferMessage = "准备分发给 ${peers.size} 台副设备…", transferError = "")
            var failures = 0
            peers.forEachIndexed { index, peer ->
                val host = if (peers.size == 1) hostOverride.takeIf { it.isNotBlank() } ?: peer.address else peer.address
                val port = _state.value.port + 1
                runCatching {
                    if (peer.negotiatedChunked(host)) {
                        transferModelChunked(file, host, port, arch, index, peers.size, peer.effectiveXferConns)
                    } else {
                        sendModelLegacy(file, host, port, arch, index, peers.size)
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

    /** Legacy HORNFILE2 sender: one socket, one coroutine, byte-for-byte unchanged. */
    private fun sendModelLegacy(file: File, host: String, port: Int, arch: String, index: Int, peerCount: Int) {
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
                    val p = (index + one) / peerCount
                    _state.value = _state.value.copy(
                        transferProgress = p.coerceIn(0f, 1f),
                        transferMessage = "分发给 ${index + 1}/${peerCount} 台：${(one * 100).toInt()}%",
                    )
                }
            }
            out.writeUTF(shaHex(md.digest()))
            out.flush()
        }
    }

    /** New parallel sender for a whole model: hash pre-pass, prelude, N chunk connections, commit. */
    private suspend fun transferModelChunked(
        file: File,
        host: String,
        port: Int,
        arch: String,
        peerIndex: Int,
        peerCount: Int,
        remoteConnections: Int,
    ) {
        val config = transferConfigNow
        val size = file.length()
        emitTransferProgress(
            peerIndex.toFloat() / peerCount.coerceAtLeast(1),
            "正在校验模型：${file.name}",
            force = true,
        )
        val slices: List<TransferSlice> =
            if (size > 0) listOf(TransferSlice.FileSlice(file, 0L, 0L, size)) else emptyList()
        val plan = buildTransferPlan(
            id = UUID.randomUUID().toString(),
            kind = ClusterTransferProtocol.KIND_MODEL,
            totalSize = size,
            name = file.name,
            arch = arch,
            slices = slices,
            chunkSize = config.chunkSize,
            shardHeaderLen = 0,
            shardRanges = emptyList(),
        )
        runNegotiatedTransfer(
            host = host,
            port = port,
            plan = plan,
            peerIndex = peerIndex,
            peerCount = peerCount,
            remoteConnections = remoteConnections,
            label = "分发给 ${peerIndex + 1}/$peerCount 台",
        )
    }

    fun sendShardToPeer(file: File, split: Int, hostOverride: String = "", arch: String = "") {
        val peers = masterSockets.values.toList()
        if (peers.isEmpty()) {
            _state.value = _state.value.copy(transferMessage = "没有在线副设备", transferError = "没有在线副设备")
            return
        }
        if (!file.isFile) {
            _state.value = _state.value.copy(transferMessage = "模型文件不存在：${file.path}", transferError = "模型文件不存在")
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
                        if (peer.negotiatedChunked(host)) {
                            transferShardChunked(file, plan, shardName, host, port, arch, index, peers.size, peer.effectiveXferConns)
                        } else {
                            sendShardLegacy(file, plan, name, host, port, arch, index, peers.size, totalToSend)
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

    /**
     * Sends one PLE row-range slice to a single peer using the chunked shard
     * transfer. The slice is a sparse copy of the PLE-only GGUF: the original
     * GGUF header plus only the rows of that device. Returns the number of
     * payload bytes written.
     */
    suspend fun sendPleSliceAwait(
        source: java.io.File,
        layout: com.hornstudio.diskinfer.data.PleSplit.Layout,
        index: Int,
        count: Int,
        peerId: String,
        arch: String = "",
    ): Result<Long> = runCatching {
        require(index in 0 until count)
        val conn = masterSockets[peerId] ?: error("副设备不在线")
        val host = conn.address
        val port = _state.value.port + 1
        val rows = layout.rowsOf(index, count)
        val startRow = rows.first
        val rowCount = rows.last - startRow + 1
        val tensorOffset = layout.dataOffset - layout.headerLen
        val header = ByteArray(layout.headerLen)
        RandomAccessFile(source, "r").use { raf ->
            raf.seek(0)
            raf.readFully(header)
        }
        val plan = GgufShardPlan(
            totalSize = layout.totalSize,
            header = header,
            dataStart = layout.headerLen.toLong(),
            ranges = listOf(GgufShardRange(tensorOffset + startRow * layout.rowBytes, rowCount * layout.rowBytes)),
        )
        val name = "ple-slice-$index-of-$count.gguf"
        require(conn.negotiatedChunked(host)) { "副设备不支持分块传输，无法发送 PLE 分片" }
        transferShardChunked(
            file = source,
            shardPlan = plan,
            shardName = name,
            host = host,
            port = port,
            arch = arch,
            peerIndex = 0,
            peerCount = 1,
            remoteConnections = conn.effectiveXferConns,
        )
        rowCount * layout.rowBytes
    }

    /** Legacy HORNSHARD2 sender: one socket, header + ranges, byte-for-byte unchanged. */
    private fun sendShardLegacy(
        file: File,
        plan: GgufShardPlan,
        name: String,
        host: String,
        port: Int,
        arch: String,
        index: Int,
        peerCount: Int,
        totalToSend: Long,
    ) {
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
                        val p = (index + one) / peerCount
                        _state.value = _state.value.copy(
                            transferProgress = p.coerceIn(0f, 1f),
                            transferMessage = "分片分发给 ${index + 1}/${peerCount} 台：${(one * 100).toInt()}%",
                        )
                    }
                }
            }
            out.writeUTF(shaHex(md.digest()))
            out.flush()
        }
    }

    /** New parallel sender for a layer shard, preserving HORNSHARD2 sparse-file layout. */
    private suspend fun transferShardChunked(
        file: File,
        shardPlan: GgufShardPlan,
        shardName: String,
        host: String,
        port: Int,
        arch: String,
        peerIndex: Int,
        peerCount: Int,
        remoteConnections: Int,
    ) {
        val config = transferConfigNow
        emitTransferProgress(
            peerIndex.toFloat() / peerCount.coerceAtLeast(1),
            "正在校验按层分片…",
            force = true,
        )
        val slices = buildShardSlices(file, shardPlan)
        val plan = buildTransferPlan(
            id = UUID.randomUUID().toString(),
            kind = ClusterTransferProtocol.KIND_SHARD,
            totalSize = shardPlan.totalSize,
            name = shardName,
            arch = arch,
            slices = slices,
            chunkSize = config.chunkSize,
            shardHeaderLen = shardPlan.header.size,
            shardRanges = shardPlan.ranges,
        )
        runNegotiatedTransfer(
            host = host,
            port = port,
            plan = plan,
            peerIndex = peerIndex,
            peerCount = peerCount,
            remoteConnections = remoteConnections,
            label = "分片分发给 ${peerIndex + 1}/$peerCount 台",
        )
    }

    /**
     * Shard payload slices in legacy hash order (header bytes first, then each
     * range), with absolute write offsets: header at 0, ranges at
     * headerLen + range offset. The sparse gap between the header and the
     * ranges is kept by the receiver's setLength(totalSize).
     */
    private fun buildShardSlices(file: File, plan: GgufShardPlan): List<TransferSlice> {
        val headerLen = plan.header.size.toLong()
        val slices = ArrayList<TransferSlice>()
        if (plan.header.isNotEmpty()) {
            slices.add(TransferSlice.ByteSlice(plan.header, 0, 0L, headerLen))
        }
        for (r in plan.ranges) {
            if (r.length <= 0L) continue
            slices.add(TransferSlice.FileSlice(file, plan.dataStart + r.offset, headerLen + r.offset, r.length))
        }
        return slices
    }

    private fun buildTransferPlan(
        id: String,
        kind: Int,
        totalSize: Long,
        name: String,
        arch: String,
        slices: List<TransferSlice>,
        chunkSize: Long,
        shardHeaderLen: Int,
        shardRanges: List<GgufShardRange>,
    ): TransferPlan {
        val expectedSha = hashSlices(slices)
        val chunks = buildChunks(slices, chunkSize)
        return TransferPlan(
            id = id,
            kind = kind,
            totalSize = totalSize,
            name = name,
            nameBase64 = Base64.encodeToString(name.toByteArray(), Base64.NO_WRAP),
            arch = arch,
            expectedSha256 = expectedSha,
            chunkSize = chunkSize,
            chunks = chunks,
            payloadBytes = slices.sumOf { it.length },
            shardHeaderLen = shardHeaderLen,
            shardRanges = shardRanges,
        )
    }

    /** Single sequential pre-pass computing the exact SHA-256 domain the legacy frames used. */
    private fun hashSlices(slices: List<TransferSlice>): String {
        val md = MessageDigest.getInstance("SHA-256")
        if (slices.isEmpty()) return shaHex(md.digest())
        val buf = ByteArray(1 shl 20)
        val file = slices.firstNotNullOfOrNull { (it as? TransferSlice.FileSlice)?.file }
        val raf = file?.let { RandomAccessFile(it, "r") }
        try {
            for (slice in slices) {
                when (slice) {
                    is TransferSlice.ByteSlice -> md.update(slice.bytes, slice.sourceOffset, slice.length.toInt())
                    is TransferSlice.FileSlice -> {
                        val reader = raf ?: throw IOException("没有可读取的模型文件")
                        reader.seek(slice.sourceOffset)
                        var left = slice.length
                        while (left > 0) {
                            val n = reader.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n < 0) throw IOException("模型文件提前结束：${slice.file.name}")
                            md.update(buf, 0, n)
                            left -= n
                        }
                    }
                }
            }
        } finally {
            runCatching { raf?.close() }
        }
        return shaHex(md.digest())
    }

    private fun buildChunks(slices: List<TransferSlice>, chunkSize: Long): List<TransferChunk> {
        val chunks = ArrayList<TransferChunk>()
        var index = 0
        for (slice in slices) {
            var offset = 0L
            while (offset < slice.length) {
                val len = minOf(chunkSize, slice.length - offset)
                chunks.add(TransferChunk(index, slice, offset, slice.targetOffset + offset, len.toInt()))
                offset += len
                index++
            }
        }
        return chunks
    }

    private suspend fun runNegotiatedTransfer(
        host: String,
        port: Int,
        plan: TransferPlan,
        peerIndex: Int,
        peerCount: Int,
        remoteConnections: Int,
        label: String,
    ) {
        val peers = peerCount.coerceAtLeast(1)
        val report: (Float) -> Unit = { fraction ->
            emitTransferProgress(
                ((peerIndex + fraction) / peers).coerceIn(0f, 1f),
                "$label：${(fraction * 100).toInt()}%",
            )
        }
        emitTransferProgress(peerIndex.toFloat() / peers, "$label：0%", force = true)
        val connectionCount = minOf(
            transferConfigNow.connections,
            remoteConnections.coerceIn(ClusterTransferConfig.MIN_CONNECTIONS, ClusterTransferConfig.MAX_CONNECTIONS),
            plan.chunks.size.coerceAtLeast(1),
        )
        val sentBytes = AtomicLong(0L)
        try {
            // Prelude: register the transfer and the expected full-file SHA-256
            // before a single payload byte moves.
            sendTransferPlan(host, port, plan)
            if (plan.chunks.isNotEmpty()) {
                coroutineScope {
                    (0 until connectionCount).map { slot ->
                        async {
                            sendChunkConnection(
                                host,
                                port,
                                plan,
                                plan.chunks.filterIndexed { chunkIndex, _ -> chunkIndex % connectionCount == slot },
                                sentBytes,
                                report,
                            )
                        }
                    }.awaitAll()
                }
            }
            sendTransferCommit(host, port, plan.id)
            emitTransferProgress(((peerIndex + 1f) / peers).coerceIn(0f, 1f), "$label：100%")
        } catch (t: Throwable) {
            sendTransferAbort(host, port, plan.id)
            throw t
        }
    }

    /** Prelude frame (HORNPLAN3) on its own short-lived connection, acked by the receiver. */
    private fun sendTransferPlan(host: String, port: Int, plan: TransferPlan) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 10_000)
            socket.soTimeout = PLAN_ACK_TIMEOUT_MS
            val out = DataOutputStream(socket.getOutputStream())
            out.writeUTF(ClusterTransferProtocol.MAGIC_PLAN)
            out.writeUTF(plan.id)
            out.writeInt(plan.kind)
            out.writeLong(plan.totalSize)
            out.writeUTF(plan.expectedSha256)
            out.writeUTF(plan.nameBase64)
            out.writeUTF(plan.arch)
            out.writeInt(plan.chunks.size)
            out.writeLong(plan.chunkSize)
            out.writeInt(plan.shardHeaderLen)
            out.writeInt(plan.shardRanges.size)
            for (r in plan.shardRanges) {
                out.writeLong(r.offset)
                out.writeLong(r.length)
            }
            out.flush()
            val ack = DataInputStream(socket.getInputStream())
            val magic = ack.readUTF()
            if (magic != ClusterTransferProtocol.MAGIC_ACK) throw IOException("分块传输握手失败：$magic")
            val status = ack.readInt()
            val message = ack.readUTF()
            if (status != ClusterTransferProtocol.STATUS_OK) {
                throw IOException(message.ifBlank { "对端拒绝分块传输" })
            }
        }
    }

    /**
     * Streams a subset of the chunks over one connection. Each chunk carries a
     * self-describing HORNFILE3 / HORNSHARD3 frame so the receiver can
     * validate every piece and write it positionally.
     */
    private fun sendChunkConnection(
        host: String,
        port: Int,
        plan: TransferPlan,
        chunks: List<TransferChunk>,
        sentBytes: AtomicLong,
        onProgress: (Float) -> Unit,
    ) {
        if (chunks.isEmpty()) return
        val magic = if (plan.kind == ClusterTransferProtocol.KIND_SHARD) {
            ClusterTransferProtocol.MAGIC_SHARD_CHUNK
        } else {
            ClusterTransferProtocol.MAGIC_FILE_CHUNK
        }
        var reader: RandomAccessFile? = null
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 10_000)
                socket.tcpNoDelay = true
                val out = DataOutputStream(socket.getOutputStream())
                val buf = ByteArray(TRANSFER_IO_BUFFER)
                for (chunk in chunks) {
                    out.writeUTF(magic)
                    out.writeUTF(plan.id)
                    out.writeLong(plan.totalSize)
                    out.writeUTF(plan.nameBase64)
                    out.writeUTF(plan.arch)
                    out.writeInt(chunk.index)
                    out.writeInt(plan.chunks.size)
                    out.writeLong(chunk.targetOffset)
                    out.writeInt(chunk.length)
                    when (val slice = chunk.slice) {
                        is TransferSlice.ByteSlice -> {
                            out.write(slice.bytes, slice.sourceOffset + chunk.sliceOffset.toInt(), chunk.length)
                            onProgress(progressFraction(sentBytes.addAndGet(chunk.length.toLong()), plan.payloadBytes))
                        }
                        is TransferSlice.FileSlice -> {
                            val raf = reader ?: RandomAccessFile(slice.file, "r").also { reader = it }
                            raf.seek(slice.sourceOffset + chunk.sliceOffset)
                            var left = chunk.length
                            while (left > 0) {
                                val n = raf.read(buf, 0, minOf(buf.size, left))
                                if (n < 0) throw IOException("模型文件提前结束：${slice.file.name}")
                                out.write(buf, 0, n)
                                left -= n
                                onProgress(progressFraction(sentBytes.addAndGet(n.toLong()), plan.payloadBytes))
                            }
                        }
                    }
                    out.flush()
                }
            }
        } finally {
            runCatching { reader?.close() }
        }
    }

    /** Commit frame (HORNDONE3): the receiver verifies the full SHA-256 and acks success/failure. */
    private fun sendTransferCommit(host: String, port: Int, transferId: String) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 10_000)
            socket.soTimeout = COMMIT_ACK_TIMEOUT_MS
            val out = DataOutputStream(socket.getOutputStream())
            out.writeUTF(ClusterTransferProtocol.MAGIC_DONE)
            out.writeUTF(transferId)
            out.flush()
            val inp = DataInputStream(socket.getInputStream())
            val magic = inp.readUTF()
            if (magic != ClusterTransferProtocol.MAGIC_ACK) throw IOException("分块传输校验确认失败：$magic")
            val status = inp.readInt()
            val message = inp.readUTF()
            if (status != ClusterTransferProtocol.STATUS_OK) {
                throw IOException(message.ifBlank { "对端完整校验失败" })
            }
        }
    }

    /** Best-effort abort so the peer deletes its partial file when we fail mid-transfer. */
    private fun sendTransferAbort(host: String, port: Int, transferId: String) {
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5_000)
                val out = DataOutputStream(socket.getOutputStream())
                out.writeUTF(ClusterTransferProtocol.MAGIC_ABORT)
                out.writeUTF(transferId)
                out.flush()
            }
        }
    }

    private fun progressFraction(done: Long, total: Long): Float =
        if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat() else 1f

    /**
     * Coalesces progress updates from all chunk connections (and all peers)
     * into at most one ClusterSnapshot write per [PROGRESS_THROTTLE_MS], so
     * four sockets streaming 64 KiB buffers cannot flood the UI state flow.
     */
    private fun emitTransferProgress(progress: Float, message: String, force: Boolean = false) {
        synchronized(progressLock) {
            val now = System.currentTimeMillis()
            if (!force && now - lastProgressEmitAt < PROGRESS_THROTTLE_MS) return
            lastProgressEmitAt = now
            _state.value = _state.value.copy(
                transferProgress = progress.coerceIn(0f, 1f),
                transferMessage = message,
            )
        }
    }

    private suspend fun startFileReceiver(port: Int) {
        val ss = ServerSocket()
        runCatching {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            fileServer = ss
        }.onFailure {
            _state.value = _state.value.copy(transferMessage = "文件接收端口 $port 启动失败：${it.message}", transferError = it.message ?: "文件接收端口启动失败")
            runCatching { ss.close() }
            return
        }
        ensureTransferReaper()
        runCatching {
            while (true) {
                val socket = ss.accept()
                fileDataSockets.add(socket)
                scope.launch {
                    try {
                        handleFileConnection(socket)
                    } finally {
                        fileDataSockets.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            }
        }.onFailure {
            if (fileServer === ss) {
                _state.value = _state.value.copy(transferMessage = "文件接收端口 $port 异常：${it.message}", transferError = it.message ?: "文件接收端口异常")
            }
        }
    }

    /** Cleans up transfers whose sender vanished (crash / Wi-Fi drop) without sending abort. */
    private fun ensureTransferReaper() {
        synchronized(progressLock) {
            if (transferReaper?.isActive == true) return
            transferReaper = scope.launch {
                while (true) {
                    delay(TRANSFER_REAPER_INTERVAL_MS)
                    cleanupStaleTransfers(System.currentTimeMillis())
                }
            }
        }
    }

    private suspend fun handleFileConnection(socket: Socket) {
        val inp: DataInputStream
        val magic: String
        try {
            inp = DataInputStream(socket.getInputStream())
            magic = inp.readUTF()
        } catch (e: Exception) {
            return
        }
        android.util.Log.i("ClusterXfer", "recv magic=$magic")
        try {
            when (magic) {
                "HORNFILE2", "HORNSHARD2" -> receiveLegacyTransfer(inp, magic)
                ClusterTransferProtocol.MAGIC_PLAN -> receiveTransferPlan(socket, inp)
                ClusterTransferProtocol.MAGIC_FILE_CHUNK,
                ClusterTransferProtocol.MAGIC_SHARD_CHUNK -> receiveChunkStream(inp, magic)
                ClusterTransferProtocol.MAGIC_DONE -> receiveTransferCommit(socket, inp)
                ClusterTransferProtocol.MAGIC_ABORT -> receiveTransferAbort(inp)
                else -> android.util.Log.w("ClusterXfer", "unknown magic=$magic")
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    /** Legacy single-socket receivers (HORNFILE2 / HORNSHARD2), logic kept identical. */
    private fun receiveLegacyTransfer(inp: DataInputStream, magic: String) {
        var target: File? = null
        runCatching {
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
                _state.value = _state.value.copy(
                    transferProgress = 1f,
                    transferMessage = "按层分片接收完成：${f.name}",
                    receivedModelPath = f.absolutePath,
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

    /**
     * Prelude handler: validates the announced transfer, preallocates one
     * RandomAccessFile per transfer and registers it in [incomingTransfers].
     */
    private fun receiveTransferPlan(socket: Socket, inp: DataInputStream) {
        var transferId = ""
        var registeredState: IncomingTransfer? = null
        try {
            require(remoteChunkedV1) { "对端未协商 chunked-v1 能力" }
            transferId = inp.readUTF()
            val kind = inp.readInt()
            require(kind == ClusterTransferProtocol.KIND_MODEL || kind == ClusterTransferProtocol.KIND_SHARD) {
                "未知传输类型 $kind"
            }
            val totalSize = inp.readLong()
            require(totalSize >= 0L) { "非法的总大小 $totalSize" }
            val expectedSha = inp.readUTF()
            require(expectedSha.length == 64) { "非法的 SHA-256 长度" }
            val name = String(Base64.decode(inp.readUTF(), Base64.NO_WRAP))
            val arch = inp.readUTF()
            val chunkCount = inp.readInt()
            val chunkSize = inp.readLong()
            val headerLen = inp.readInt()
            val nRanges = inp.readInt()
            require(nRanges in 0..MAX_TRANSFER_RANGES) { "非法的层范围数量 $nRanges" }
            val ranges = ArrayList<GgufShardRange>(nRanges)
            repeat(nRanges) {
                val off = inp.readLong()
                val len = inp.readLong()
                require(off >= 0L && len >= 0L) { "非法的层范围" }
                ranges.add(GgufShardRange(off, len))
            }
            require(chunkSize in ClusterTransferConfig.MIN_CHUNK_SIZE..ClusterTransferConfig.MAX_CHUNK_SIZE) {
                "非法的分块大小 $chunkSize"
            }
            require(chunkCount in 0..MAX_TRANSFER_CHUNKS) { "非法的分块数量 $chunkCount" }
            val payloadBytes: Long
            if (kind == ClusterTransferProtocol.KIND_MODEL) {
                require(headerLen == 0 && ranges.isEmpty()) { "整模型传输不接受层范围" }
                payloadBytes = totalSize
                val expectedChunks = if (payloadBytes == 0L) 0L else (payloadBytes - 1) / chunkSize + 1
                require(chunkCount.toLong() == expectedChunks) { "分块数量与总大小不一致" }
            } else {
                require(headerLen >= 0 && headerLen.toLong() <= totalSize) { "非法的头部长度 $headerLen" }
                val dataArea = totalSize - headerLen
                require(ranges.all { it.offset <= dataArea - it.length }) { "层范围越界" }
                payloadBytes = headerLen.toLong() + ranges.sumOf { it.length }
                require((chunkCount == 0) == (payloadBytes == 0L)) { "空传输分块数量不一致" }
            }

            cleanupStaleTransfers(System.currentTimeMillis())
            if (incomingTransfers.containsKey(transferId)) {
                writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "重复的传输 id：$transferId")
                return
            }
            val dir = File(context.filesDir, "cluster-models").apply { mkdirs() }
            val safe = safeModelName(name)
            val file = File(dir, safe)
            if (file.exists()) file.delete()
            val raf = RandomAccessFile(file, "rw")
            try {
                raf.setLength(totalSize)
            } catch (e: Exception) {
                runCatching { raf.close() }
                runCatching { file.delete() }
                throw e
            }
            val state = IncomingTransfer(
                id = transferId,
                kind = kind,
                totalSize = totalSize,
                name = name,
                arch = arch,
                expectedSha256 = expectedSha,
                chunkCount = chunkCount,
                chunkSize = chunkSize,
                headerLen = headerLen,
                ranges = ranges,
                payloadBytes = payloadBytes,
                file = file,
                raf = raf,
            )
            if (incomingTransfers.putIfAbsent(transferId, state) != null) {
                runCatching { raf.close() }
                runCatching { file.delete() }
                writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "重复的传输 id：$transferId")
                return
            }
            registeredState = state
            writeAck(socket, ClusterTransferProtocol.STATUS_OK, "")
            android.util.Log.i(
                "ClusterXfer",
                "plan id=$transferId kind=$kind size=$totalSize chunks=$chunkCount chunkSize=$chunkSize name=$name",
            )
        } catch (e: Exception) {
            android.util.Log.e("ClusterXfer", "plan rejected id=$transferId", e)
            runCatching { writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, e.message ?: "拒绝分块传输") }
            val registered = registeredState
            if (registered != null) {
                failIncomingTransfer(registered, e.message ?: "拒绝分块传输")
            } else {
                reportTransferFailure(e.message ?: "拒绝分块传输")
            }
        }
    }

    private fun writeAck(socket: Socket, status: Int, message: String) {
        val out = DataOutputStream(socket.getOutputStream())
        out.writeUTF(ClusterTransferProtocol.MAGIC_ACK)
        out.writeInt(status)
        out.writeUTF(message)
        out.flush()
    }

    /**
     * Chunk connection reader: one socket can carry many self-describing
     * HORNFILE3 / HORNSHARD3 frames. Every frame is validated against the
     * registered transfer and written positionally into the preallocated file.
     */
    private fun receiveChunkStream(inp: DataInputStream, firstMagic: String) {
        val buffer = ByteArray(TRANSFER_IO_BUFFER)
        var magic = firstMagic
        var transfer: IncomingTransfer? = null
        try {
            while (true) {
                if (magic != ClusterTransferProtocol.MAGIC_FILE_CHUNK && magic != ClusterTransferProtocol.MAGIC_SHARD_CHUNK) {
                    throw IOException("未知分块帧 magic=$magic")
                }
                val transferId = inp.readUTF()
                val totalSize = inp.readLong()
                val name = String(Base64.decode(inp.readUTF(), Base64.NO_WRAP))
                val arch = inp.readUTF()
                val chunkIndex = inp.readInt()
                val chunkCount = inp.readInt()
                val offset = inp.readLong()
                val length = inp.readInt()
                val state = incomingTransfers[transferId]
                    ?: throw IOException("未知传输 $transferId（缺少 HORNPLAN3 预处理帧）")
                transfer = state
                validateChunkFrame(state, magic, totalSize, name, arch, chunkIndex, chunkCount, offset, length)
                state.touch()
                var remaining = length
                var position = offset
                while (remaining > 0) {
                    val n = inp.read(buffer, 0, minOf(buffer.size, remaining))
                    if (n < 0) throw IOException("分块数据中断：$chunkIndex/$chunkCount")
                    synchronized(state.lock) {
                        if (state.closed.get()) throw IOException("传输已关闭")
                        state.raf.seek(position)
                        state.raf.write(buffer, 0, n)
                    }
                    position += n
                    remaining -= n
                    val written = state.bytesWritten.addAndGet(n.toLong())
                    emitTransferProgress(
                        progressFraction(written, state.payloadBytes),
                        if (state.kind == ClusterTransferProtocol.KIND_SHARD) {
                            "正在接收按层分片：${(progressFraction(written, state.payloadBytes) * 100).toInt()}%"
                        } else {
                            "正在接收模型：${(progressFraction(written, state.payloadBytes) * 100).toInt()}%"
                        },
                    )
                }
                state.markChunk(chunkIndex)
                state.touch()
                magic = try {
                    inp.readUTF()
                } catch (e: EOFException) {
                    // A chunk connection may end cleanly once it has pushed its
                    // share; completeness is guarded by the bitmap + commit frame.
                    return
                }
            }
        } catch (e: EOFException) {
            return
        } catch (e: Exception) {
            android.util.Log.e("ClusterXfer", "chunk stream failed", e)
            transfer?.let { state ->
                if (!state.closed.get()) failIncomingTransfer(state, e.message ?: "分块传输中断")
            }
        }
    }

    private fun validateChunkFrame(
        state: IncomingTransfer,
        magic: String,
        totalSize: Long,
        name: String,
        arch: String,
        chunkIndex: Int,
        chunkCount: Int,
        offset: Long,
        length: Int,
    ) {
        val expectedKind =
            if (magic == ClusterTransferProtocol.MAGIC_SHARD_CHUNK) ClusterTransferProtocol.KIND_SHARD else ClusterTransferProtocol.KIND_MODEL
        require(state.kind == expectedKind) { "传输类型不匹配" }
        require(totalSize == state.totalSize) { "总大小不一致" }
        require(name == state.name) { "文件名不一致" }
        require(arch == state.arch) { "架构不一致" }
        require(chunkCount == state.chunkCount) { "分块数量不一致" }
        require(chunkIndex in 0 until state.chunkCount) { "分块索引越界 $chunkIndex/${state.chunkCount}" }
        require(length >= 0 && offset >= 0L && offset <= state.totalSize - length.toLong()) { "分块范围越界" }
    }

    /**
     * Commit handler: waits for the last in-flight chunks, verifies the full
     * SHA-256 over the assembled file, then publishes receivedModelPath (only
     * after the checksum passed) and acks the sender.
     */
    private suspend fun receiveTransferCommit(socket: Socket, inp: DataInputStream) {
        var transfer: IncomingTransfer? = null
        try {
            val transferId = inp.readUTF()
            val state = incomingTransfers[transferId]
            if (state == null) {
                writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "未知传输 $transferId")
                return
            }
            transfer = state
            val deadline = System.currentTimeMillis() + COMMIT_WAIT_TIMEOUT_MS
            while (!state.isComplete() && !state.closed.get() && System.currentTimeMillis() < deadline) {
                delay(50)
            }
            if (state.closed.get()) {
                runCatching { writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "传输已中止") }
                return
            }
            if (!state.isComplete()) {
                runCatching { writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "分块未收齐") }
                failIncomingTransfer(state, "等待分块超时（${state.receivedChunkCount()}/${state.chunkCount}）")
                return
            }
            val actualSha = synchronized(state.lock) { computeFileSha(state) }
            if (actualSha != state.expectedSha256) {
                runCatching { writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, "SHA-256 校验失败") }
                failIncomingTransfer(state, "SHA-256 校验失败 expected=${state.expectedSha256} actual=$actualSha")
                return
            }
            synchronized(state.lock) {
                if (state.closed.get()) throw IOException("传输已在中止")
                state.closed.set(true)
            }
            closeIncomingFile(state)
            incomingTransfers.remove(transferId, state)
            val isPleSlice = state.file.name.startsWith("ple-slice-")
            _state.value = _state.value.copy(
                transferProgress = 1f,
                transferMessage = when {
                    isPleSlice -> "PLE 分片接收完成：${state.file.name}"
                    state.kind == ClusterTransferProtocol.KIND_SHARD -> "按层分片接收完成：${state.file.name}"
                    else -> "模型接收完成：${state.file.name}"
                },
                receivedModelPath = if (isPleSlice) "" else state.file.absolutePath,
                receivedPleSlicePath = if (isPleSlice) state.file.absolutePath else _state.value.receivedPleSlicePath,
                receivedModelArch = state.arch,
                transferError = "",
            )
            writeAck(socket, ClusterTransferProtocol.STATUS_OK, "")
        } catch (e: Exception) {
            android.util.Log.e("ClusterXfer", "commit failed", e)
            runCatching { writeAck(socket, ClusterTransferProtocol.STATUS_ERROR, e.message ?: "完整校验失败") }
            transfer?.let { state ->
                if (!state.closed.get()) failIncomingTransfer(state, e.message ?: "完整校验失败")
            }
        }
    }

    private fun receiveTransferAbort(inp: DataInputStream) {
        val transferId = inp.readUTF()
        val state = incomingTransfers[transferId] ?: return
        failIncomingTransfer(state, "对端中止了传输")
    }

    /** Full-file SHA-256 over the legacy hash domain (whole file, or header + ranges in order). */
    private fun computeFileSha(state: IncomingTransfer): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        if (state.kind == ClusterTransferProtocol.KIND_MODEL) {
            state.raf.seek(0)
            var left = state.totalSize
            while (left > 0) {
                val n = state.raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("读取接收文件失败")
                md.update(buf, 0, n)
                left -= n
            }
        } else {
            state.raf.seek(0)
            var left = state.headerLen.toLong()
            while (left > 0) {
                val n = state.raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("读取接收文件头部失败")
                md.update(buf, 0, n)
                left -= n
            }
            for (range in state.ranges) {
                state.raf.seek(state.headerLen.toLong() + range.offset)
                var rangeLeft = range.length
                while (rangeLeft > 0) {
                    val n = state.raf.read(buf, 0, minOf(buf.size.toLong(), rangeLeft).toInt())
                    if (n < 0) throw IOException("读取接收文件分层数据失败")
                    md.update(buf, 0, n)
                    rangeLeft -= n
                }
            }
        }
        return shaHex(md.digest())
    }

    private fun closeIncomingFile(state: IncomingTransfer) {
        synchronized(state.lock) {
            if (state.fileClosed.compareAndSet(false, true)) {
                runCatching { state.raf.close() }
            }
        }
    }

    /** Deletes a partial file and publishes an error state exactly once per transfer. */
    private fun failIncomingTransfer(state: IncomingTransfer, message: String) {
        if (!state.closed.compareAndSet(false, true)) return
        incomingTransfers.remove(state.id, state)
        closeIncomingFile(state)
        runCatching { state.file.delete() }
        android.util.Log.w("ClusterXfer", "transfer ${state.id} failed: $message")
        reportTransferFailure(message)
    }

    private fun reportTransferFailure(message: String) {
        synchronized(progressLock) {
            lastProgressEmitAt = System.currentTimeMillis()
        }
        _state.value = _state.value.copy(
            transferMessage = "接收失败：$message",
            transferError = message,
            transferProgress = 0f,
        )
    }

    private fun cleanupStaleTransfers(now: Long) {
        if (incomingTransfers.isEmpty()) return
        incomingTransfers.values
            .filter { state -> !state.closed.get() && now - state.lastActivityAt.get() > TRANSFER_STALE_TIMEOUT_MS }
            .forEach { state ->
                failIncomingTransfer(state, "接收超时（对端 ${TRANSFER_STALE_TIMEOUT_MS / 1000} 秒无数据）")
            }
    }

    private fun cleanupIncomingTransfers() {
        val states = incomingTransfers.values.toList()
        incomingTransfers.clear()
        states.forEach { state ->
            if (state.closed.compareAndSet(false, true)) {
                closeIncomingFile(state)
                runCatching { state.file.delete() }
            }
        }
    }

    private fun shaHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun safeModelName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "cluster-model.gguf" }

    private fun parseXferCapabilities(obj: JSONObject): List<String> {
        val array = obj.optJSONArray("xfer") ?: return emptyList()
        val caps = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val cap = array.optString(i, "")
            if (cap.isNotBlank()) caps.add(cap)
        }
        return caps
    }

    private fun putXferCapabilities(obj: JSONObject): JSONObject {
        val config = transferConfigNow
        val caps = JSONArray()
        caps.put(ClusterTransferProtocol.CAPABILITY)
        obj.put("xfer", caps)
        obj.put("xferConns", config.connections)
        obj.put("xferChunk", config.chunkSize)
        return obj
    }

    fun stop() {
        synchronized(jobs) {
            jobs.forEach { it.cancel() }
            jobs.clear()
        }
        runCatching { udp?.close() }
        runCatching { server?.close() }
        runCatching { worker?.close() }
        runCatching { fileServer?.close() }
        fileServer = null
        runCatching { transferReaper?.cancel() }
        transferReaper = null
        fileDataSockets.forEach { runCatching { it.close() } }
        fileDataSockets.clear()
        cleanupIncomingTransfers()
        remoteChunkedV1 = false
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
        plePlans: Map<String, org.json.JSONObject> = emptyMap(),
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
                join.optInt("freeMem", 0), join.optInt("cores", 0), join.optDouble("load", 0.0).toFloat(),
                parseXferCapabilities(join),
                join.optInt("xferConns", ClusterTransferConfig.DEFAULT_CONNECTIONS))
            masterSockets[peerId] = conn
            val welcome = JSONObject()
                .put("type", "welcome")
                .put("group", _state.value.groupName)
                .put("port", _state.value.port)
                .put("filePort", _state.value.port + 1)
            putXferCapabilities(welcome)
            socket.getOutputStream().write((welcome.toString() + "\n").toByteArray())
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
            putXferCapabilities(join)
            out.write((join.toString() + "\n").toByteArray())
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val first = reader.readLine() ?: error("主设备没有响应")
            val welcome = JSONObject(first)
            if (welcome.optString("type") != "welcome") {
                error(welcome.optString("reason", "加入失败"))
            }
            remoteChunkedV1 = parseXferCapabilities(welcome).contains(ClusterTransferProtocol.CAPABILITY)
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
        File("/proc/loadavg").readText().trim().split(" ").firstOrNull()?.toFloatOrNull() ?: 0f
    }.getOrDefault(0f)

    private fun freeMemMiB(): Int = runCatching {
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        (info.availMem / 1024 / 1024).toInt()
    }.getOrDefault(0)

    private fun newCode(): String = "%06d".format(Random.nextInt(1_000_000))

    /**
     * Receiver-side transfer state. One RandomAccessFile per transfer, a chunk
     * bitmap for completeness, an aggregated byte counter for progress and the
     * expected full-file SHA-256 from the prelude.
     */
    private class IncomingTransfer(
        val id: String,
        val kind: Int,
        val totalSize: Long,
        val name: String,
        val arch: String,
        val expectedSha256: String,
        val chunkCount: Int,
        val chunkSize: Long,
        val headerLen: Int,
        val ranges: List<GgufShardRange>,
        val payloadBytes: Long,
        val file: File,
        val raf: RandomAccessFile,
    ) {
        val lock = Any()
        val closed = AtomicBoolean(false)
        val fileClosed = AtomicBoolean(false)
        val bytesWritten = AtomicLong(0L)
        val lastActivityAt = AtomicLong(System.currentTimeMillis())
        private val chunkBits = BitSet(chunkCount)
        private var chunksReceived = 0

        fun touch() {
            lastActivityAt.set(System.currentTimeMillis())
        }

        fun markChunk(index: Int) {
            synchronized(lock) {
                if (!chunkBits.get(index)) {
                    chunkBits.set(index)
                    chunksReceived++
                }
            }
        }

        fun receivedChunkCount(): Int = synchronized(lock) { chunksReceived }

        fun isComplete(): Boolean = synchronized(lock) { chunkCount == 0 || chunksReceived >= chunkCount }
    }

    private sealed class TransferSlice {
        abstract val targetOffset: Long
        abstract val length: Long

        class FileSlice(
            val file: File,
            val sourceOffset: Long,
            override val targetOffset: Long,
            override val length: Long,
        ) : TransferSlice()

        class ByteSlice(
            val bytes: ByteArray,
            val sourceOffset: Int,
            override val targetOffset: Long,
            override val length: Long,
        ) : TransferSlice()
    }

    private class TransferChunk(
        val index: Int,
        val slice: TransferSlice,
        val sliceOffset: Long,
        val targetOffset: Long,
        val length: Int,
    )

    private class TransferPlan(
        val id: String,
        val kind: Int,
        val totalSize: Long,
        val name: String,
        val nameBase64: String,
        val arch: String,
        val expectedSha256: String,
        val chunkSize: Long,
        val chunks: List<TransferChunk>,
        val payloadBytes: Long,
        val shardHeaderLen: Int,
        val shardRanges: List<GgufShardRange>,
    )

    private companion object {
        const val TRANSFER_IO_BUFFER = 64 * 1024
        const val PROGRESS_THROTTLE_MS = 150L
        const val PLAN_ACK_TIMEOUT_MS = 60_000
        const val COMMIT_ACK_TIMEOUT_MS = 180_000
        const val COMMIT_WAIT_TIMEOUT_MS = 60_000L
        const val TRANSFER_REAPER_INTERVAL_MS = 30_000L
        const val TRANSFER_STALE_TIMEOUT_MS = 180_000L
        const val MAX_TRANSFER_CHUNKS = 1 shl 22
        const val MAX_TRANSFER_RANGES = 1 shl 16
    }
}
