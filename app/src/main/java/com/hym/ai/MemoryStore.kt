package com.hym.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val meta: String = "✦ HYM AI",
    val planSteps: String = "",
    val planRouteJson: String = "",
    val planState: String = "none",
    val isSensitive: Boolean = false,
    val imagePath: String = ""
)

data class ChatSession(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messages: MutableList<ChatMessage>
)

object MemoryStore {
    private const val PREFS = "hym_ai_memory_v3"
    private const val K_FACTS = "nickname_facts"
    private const val K_CHAT = "chat_history"
    private const val K_SESSIONS = "chat_sessions_v1"
    private const val K_ACTIVE_SESSION = "active_session_id"

    fun getFacts(ctx: Context): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_FACTS, "{}") ?: "{}"
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) map[k] = v
            }
        } catch (_: Exception) {
        }
        return map
    }

    fun saveFact(ctx: Context, key: String, value: String) {
        val k = key.trim()
        val v = value.trim()
        if (k.isEmpty() || v.isEmpty()) return
        val map = getFacts(ctx)
        map[k] = v
        persistFacts(ctx, map)
    }

    fun removeFact(ctx: Context, key: String) {
        val map = getFacts(ctx)
        map.remove(key)
        persistFacts(ctx, map)
    }

    private fun persistFacts(ctx: Context, map: Map<String, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(K_FACTS, obj.toString()).apply()
    }

    fun resolveAlias(ctx: Context, query: String): String? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val facts = getFacts(ctx)
        for ((k, v) in facts) {
            if (k.lowercase() == q || k.lowercase().contains(q)) {
                return v
            }
        }
        return null
    }

    fun formatFactsForPrompt(ctx: Context): String {
        val facts = getFacts(ctx)
        if (facts.isEmpty()) return "none"
        return facts.entries.take(15).joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun loadSessions(ctx: Context): MutableList<ChatSession> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(K_SESSIONS, null)
        val list = ArrayList<ChatSession>()

        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").ifBlank { "s_${System.currentTimeMillis()}_$i" }
                    val title = o.optString("title").ifBlank { "New Chat" }
                    val updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                    val msgs = parseMessagesArray(o.optJSONArray("messages"))
                    list.add(ChatSession(id, title, updatedAt, msgs))
                }
            } catch (_: Exception) {
            }
        } else {
            // Migrate legacy single chat history cleanly
            val legacy = loadLegacyChat(ctx)
            if (legacy.isNotEmpty()) {
                val firstUser = legacy.firstOrNull { it.isUser }?.text?.take(34) ?: "Previous Chat"
                list.add(ChatSession("s_migrated", firstUser, System.currentTimeMillis(), legacy))
                saveSessions(ctx, list)
            }
        }
        return list
    }

    fun saveSessions(ctx: Context, sessions: List<ChatSession>) {
        val trimmedSessions = sessions.sortedByDescending { it.updatedAt }.take(25)
        val arr = JSONArray()
        for (s in trimmedSessions) {
            val msgsTrimmed = if (s.messages.size > 50) s.messages.takeLast(50) else s.messages
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("updatedAt", s.updatedAt)
                    .put("messages", serializeMessages(msgsTrimmed))
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(K_SESSIONS, arr.toString())
            .apply()
    }

    fun getActiveSessionId(ctx: Context): String {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_ACTIVE_SESSION, "") ?: ""
    }

    fun setActiveSessionId(ctx: Context, sessionId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(K_ACTIVE_SESSION, sessionId)
            .apply()
    }

    fun deleteImageFiles(paths: List<String>) {
        for (p in paths) {
            if (p.isNotBlank()) {
                try { File(p).delete() } catch (_: Exception) {}
            }
        }
    }

    private fun loadLegacyChat(ctx: Context): MutableList<ChatMessage> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_CHAT, "[]") ?: "[]"
        return try {
            parseMessagesArray(JSONArray(raw))
        } catch (_: Exception) {
            ArrayList()
        }
    }

    private fun parseMessagesArray(arr: JSONArray?): MutableList<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        if (arr == null) return list
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(
                ChatMessage(
                    id = o.optLong("id", System.currentTimeMillis() + i),
                    isUser = o.optBoolean("isUser", false),
                    text = o.optString("text", ""),
                    meta = o.optString("meta", "✦ HYM AI"),
                    planSteps = o.optString("planSteps", ""),
                    planRouteJson = o.optString("planRouteJson", ""),
                    planState = o.optString("planState", "none"),
                    isSensitive = o.optBoolean("isSensitive", false),
                    imagePath = o.optString("imagePath", "")
                )
            )
        }
        return list
    }

    private fun serializeMessages(messages: List<ChatMessage>): JSONArray {
        val arr = JSONArray()
        for (m in messages) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("isUser", m.isUser)
                    .put("text", m.text)
                    .put("meta", m.meta)
                    .put("planSteps", m.planSteps)
                    .put("planRouteJson", m.planRouteJson)
                    .put("planState", m.planState)
                    .put("isSensitive", m.isSensitive)
                    .put("imagePath", m.imagePath)
            )
        }
        return arr
    }
}
