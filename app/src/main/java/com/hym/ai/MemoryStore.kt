package com.hym.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val meta: String = "✦ HYM AI",
    val planSteps: String = "",
    val planRouteJson: String = "",
    val planState: String = "none", // none | pending | approved | cancelled | done | failed
    val isSensitive: Boolean = false
)

object MemoryStore {
    private const val PREFS = "hym_ai_memory_v3"
    private const val K_FACTS = "nickname_facts"
    private const val K_CHAT = "chat_history"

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

    fun loadChat(ctx: Context): MutableList<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_CHAT, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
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
                        isSensitive = o.optBoolean("isSensitive", false)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun saveChat(ctx: Context, messages: List<ChatMessage>) {
        val trimmed = if (messages.size > 40) messages.takeLast(40) else messages
        val arr = JSONArray()
        for (m in trimmed) {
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
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(K_CHAT, arr.toString()).apply()
    }

    fun clearChat(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(K_CHAT).apply()
    }
}
