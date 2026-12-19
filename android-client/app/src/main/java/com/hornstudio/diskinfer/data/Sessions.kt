package com.hornstudio.diskinfer.data

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.Executors

data class StoredMessage(
    val id: Long,
    val role: String,
    val content: String,
    val reasoning: String = "",
    val tokens: Int = 0,
    val elapsedMs: Long = 0,
    val firstTokenMs: Long = 0,
    val sPerToken: Double = 0.0,
    val stopped: Boolean = false,
    val engineLabel: String = "",
    val imagePath: String = "",
    val imageName: String = "",
    val fileName: String = "",
    val fileText: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("role", role)
        put("content", content)
        put("reasoning", reasoning)
        put("tokens", tokens)
        put("elapsedMs", elapsedMs)
        put("firstTokenMs", firstTokenMs)
        put("sPerToken", sPerToken)
        put("stopped", stopped)
        put("engineLabel", engineLabel)
        put("imagePath", imagePath)
        put("imageName", imageName)
        put("fileName", fileName)
        put("fileText", fileText)
    }

    companion object {
        fun fromJson(o: JSONObject) = StoredMessage(
            id = o.optLong("id"),
            role = o.optString("role", "assistant"),
            content = o.optString("content"),
            reasoning = o.optString("reasoning", ""),
            tokens = o.optInt("tokens"),
            elapsedMs = o.optLong("elapsedMs"),
            firstTokenMs = o.optLong("firstTokenMs"),
            sPerToken = o.optDouble("sPerToken", 0.0),
            stopped = o.optBoolean("stopped", false),
            engineLabel = o.optString("engineLabel", ""),
            imagePath = o.optString("imagePath", ""),
            imageName = o.optString("imageName", ""),
            fileName = o.optString("fileName", ""),
            fileText = o.optString("fileText", ""),
        )
    }
}

data class ChatSession(
    val id: String,
    var title: String,
    val createdAt: Long,
    var updatedAt: Long,
    var messages: List<StoredMessage>,
)

class SessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, "sessions.json")
    private val prefs = appContext.getSharedPreferences("diskinfer_prefs", Context.MODE_PRIVATE)

    val sessions = mutableStateListOf<ChatSession>()
    var currentId: String? = null
        private set
    private var readable = true

    // Process-wide: a replacement ViewModel can appear before its predecessor's
    // final write finishes. Retain only the latest version until it commits.
    private companion object {
        val writer = Executors.newSingleThreadExecutor()
        val latest = mutableMapOf<File, List<ChatSession>>()
        val scheduled = mutableSetOf<File>()

        fun drain(target: File) {
            while (true) {
                val snapshot = synchronized(latest) { latest.getValue(target) }
                val committed = try {
                    writeSnapshot(target, snapshot)
                    true
                } catch (e: Exception) {
                    Log.e("SessionStore", "Cannot save sessions; keeping previous file", e)
                    false
                }
                synchronized(latest) {
                    if (latest[target] === snapshot) {
                        if (committed) latest.remove(target)
                        scheduled.remove(target)
                        return
                    }
                }
            }
        }

        fun writeSnapshot(target: File, snapshot: List<ChatSession>) {
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { stream ->
                val out = stream.bufferedWriter(Charsets.UTF_8)
                out.append('[')
                snapshot.forEachIndexed { index, s ->
                    if (index != 0) out.append(',')
                    out.append("{\"id\":").append(JSONObject.quote(s.id))
                        .append(",\"title\":").append(JSONObject.quote(s.title))
                        .append(",\"createdAt\":").append(s.createdAt.toString())
                        .append(",\"updatedAt\":").append(s.updatedAt.toString())
                        .append(",\"messages\":[")
                    s.messages.forEachIndexed { j, message ->
                        if (j != 0) out.append(',')
                        out.append(message.toJson().toString())
                    }
                    out.append("]}")
                }
                out.append(']')
                out.flush()
                stream.fd.sync()
            }
            // Same-directory rename replaces the old file atomically or throws.
            Os.rename(tmp.path, target.path)
        }
    }

    init {
        load()
    }

    private fun load() {
        try {
            currentId = prefs.getString("currentSessionId", null)
            val pending = synchronized(latest) { latest[file] }
            if (pending != null) {
                sessions.addAll(pending.sortedByDescending { it.updatedAt }.map { it.copy() })
                if (sessions.none { it.id == currentId }) currentId = null
                return
            }
            try {
                Os.stat(file.path)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.ENOENT) return
                throw e
            }
            val raw = InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()).use { it.readText() }
            require('\u0000' !in raw) { "Unexpected NUL in sessions" }
            val input = JSONTokener(raw)
            val arr = JSONArray(input)
            require(input.nextClean() == '\u0000') { "Trailing data after sessions" }
            val list = ArrayList<ChatSession>()
            val ids = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.get("id") as String
                require(id.isNotBlank() && ids.add(id)) { "Invalid session ID" }
                val msgs = ArrayList<StoredMessage>()
                val ma = o.getJSONArray("messages")
                for (j in 0 until ma.length()) msgs.add(StoredMessage.fromJson(ma.getJSONObject(j)))
                list.add(
                    ChatSession(
                        id = id,
                        title = o.optString("title", "新对话"),
                        createdAt = o.optLong("createdAt"),
                        updatedAt = o.optLong("updatedAt"),
                        messages = msgs,
                    )
                )
            }
            sessions.clear()
            sessions.addAll(list.sortedByDescending { it.updatedAt })
            if (currentId != null && sessions.none { it.id == currentId }) currentId = null
        } catch (e: Exception) {
            readable = false
            Log.e("SessionStore", "Cannot load sessions; persistence disabled to protect history", e)
        }
    }

    fun save() {
        if (!readable) return
        saveSelection()
        // All mutable session fields are captured on the caller (main thread).
        // Message lists are owned by the store and replaced, never mutated.
        val snapshot = sessions.map { it.copy() }
        val target = file
        synchronized(latest) {
            latest[target] = snapshot
            if (scheduled.add(target)) writer.execute { drain(target) }
        }
    }

    private fun saveSelection() {
        if (readable && prefs.getString("currentSessionId", null) != currentId) {
            prefs.edit().putString("currentSessionId", currentId).apply()
        }
    }

    fun find(id: String?): ChatSession? = sessions.firstOrNull { it.id == id }

    fun create(): ChatSession {
        val now = System.currentTimeMillis()
        val s = ChatSession(UUID.randomUUID().toString(), "新对话", now, now, emptyList())
        sessions.add(0, s)
        currentId = s.id
        save()
        return s
    }

    fun updateMessages(id: String, messages: List<StoredMessage>) {
        val s = sessions.firstOrNull { it.id == id } ?: return
        if (s.messages == messages) {
            // If a prior write failed, retry without altering the session timestamp.
            if (synchronized(latest) { file in latest && file !in scheduled }) save()
            return
        }
        s.messages = messages.toList()
        s.updatedAt = System.currentTimeMillis()
        if (messages.isNotEmpty()) {
            val firstUser = messages.firstOrNull { it.role == "user" }?.content
            if (!firstUser.isNullOrBlank() && s.title == "新对话") {
                s.title = firstUser.replace('\n', ' ').take(24)
            }
        }
        save()
    }

    fun delete(id: String) {
        sessions.removeAll { it.id == id }
        if (currentId == id) {
            currentId = sessions.firstOrNull()?.id
        }
        save()
    }

    fun setCurrent(id: String) {
        currentId = id
        saveSelection()
    }
}
