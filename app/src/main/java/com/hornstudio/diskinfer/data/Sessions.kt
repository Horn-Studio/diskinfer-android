package com.hornstudio.diskinfer.data

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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

    init {
        load()
    }

    var currentId: String? = null
        private set

    private fun load() {
        currentId = prefs.getString("currentSessionId", null)
        if (!file.exists()) return
        try {
            val arr = JSONArray(file.readText())
            val list = ArrayList<ChatSession>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val msgs = ArrayList<StoredMessage>()
                val ma = o.optJSONArray("messages") ?: JSONArray()
                for (j in 0 until ma.length()) msgs.add(StoredMessage.fromJson(ma.getJSONObject(j)))
                list.add(
                    ChatSession(
                        id = o.optString("id"),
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
        } catch (_: Exception) {
        }
    }

    fun save() {
        try {
            val arr = JSONArray()
            for (s in sessions) {
                val o = JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("createdAt", s.createdAt)
                    put("updatedAt", s.updatedAt)
                    val ma = JSONArray()
                    for (m in s.messages) ma.put(m.toJson())
                    put("messages", ma)
                }
                arr.put(o)
            }
            file.writeText(arr.toString())
        } catch (_: Exception) {
        }
        prefs.edit().putString("currentSessionId", currentId).apply()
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
        s.messages = messages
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
        save()
    }
}
