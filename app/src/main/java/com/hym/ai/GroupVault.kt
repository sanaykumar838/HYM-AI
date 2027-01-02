package com.hym.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class FbGroupItem(
    val id: String,
    val name: String,
    val url: String,
    val status: String = "PENDING", // PENDING | POSTED | SKIPPED
    val lastPostedAt: Long = 0L,
    val note: String = ""
)

data class VaultStats(
    val total: Int,
    val pending: Int,
    val posted: Int,
    val skipped: Int
)

object GroupVault {
    private const val PREFS = "hym_fb_group_vault_v1"
    private const val K_GROUPS = "groups_json"

    @Synchronized
    fun loadAll(ctx: Context): MutableList<FbGroupItem> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_GROUPS, "[]") ?: "[]"
        val out = ArrayList<FbGroupItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                out.add(
                    FbGroupItem(
                        id = o.optString("id").ifBlank { extractGroupId(url) },
                        name = o.optString("name").ifBlank { "Group ${i + 1}" },
                        url = url,
                        status = o.optString("status", "PENDING"),
                        lastPostedAt = o.optLong("lastPostedAt", 0L),
                        note = o.optString("note", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    private fun saveAll(ctx: Context, list: List<FbGroupItem>) {
        val arr = JSONArray()
        for (g in list) {
            arr.put(
                JSONObject()
                    .put("id", g.id)
                    .put("name", g.name)
                    .put("url", g.url)
                    .put("status", g.status)
                    .put("lastPostedAt", g.lastPostedAt)
                    .put("note", g.note)
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(K_GROUPS, arr.toString())
            .commit() // Synchronous atomic commit so crash/net-drop never loses progress!
    }

    @Synchronized
    fun getStats(ctx: Context): VaultStats {
        val all = loadAll(ctx)
        return VaultStats(
            total = all.size,
            pending = all.count { it.status == "PENDING" },
            posted = all.count { it.status == "POSTED" },
            skipped = all.count { it.status == "SKIPPED" }
        )
    }

    @Synchronized
    fun getNextPendingBatch(ctx: Context, count: Int): List<FbGroupItem> {
        val safeCount = count.coerceIn(1, 15)
        return loadAll(ctx).filter { it.status == "PENDING" }.take(safeCount)
    }

    @Synchronized
    fun markStatus(ctx: Context, groupId: String, status: String, note: String = "") {
        val all = loadAll(ctx)
        val idx = all.indexOfFirst { it.id == groupId }
        if (idx != -1) {
            val prev = all[idx]
            all[idx] = prev.copy(
                status = status,
                lastPostedAt = if (status == "POSTED") System.currentTimeMillis() else prev.lastPostedAt,
                note = note.take(90)
            )
            saveAll(ctx, all)
        }
    }

    @Synchronized
    fun resetAllToPending(ctx: Context): Int {
        val all = loadAll(ctx)
        val updated = all.map { it.copy(status = "PENDING", note = "") }
        saveAll(ctx, updated)
        return updated.size
    }

    @Synchronized
    fun clearAll(ctx: Context) {
        saveAll(ctx, emptyList())
    }

    @Synchronized
    fun importFromBulkText(ctx: Context, rawText: String): Int {
        val existing = loadAll(ctx)
        val seenIds = existing.map { it.id.lowercase() }.toHashSet()
        var added = 0

        val urlRegex = Regex("https?://(?:www\\.|m\\.|mbasic\\.|web\\.)?facebook\\.com/groups/([a-zA-Z0-9._-]+)", RegexOption.IGNORE_CASE)
        val lines = rawText.lines()
        for (line in lines) {
            val m = urlRegex.find(line) ?: continue
            val slug = m.groupValues[1].trim('/')
            if (slug.isEmpty() || slug.lowercase() in setOf("feed", "discover", "joins", "create", "notifications")) continue
            val normUrl = "https://m.facebook.com/groups/$slug/"
            val idKey = slug.lowercase()
            if (seenIds.add(idKey)) {
                val beforeUrl = line.substring(0, m.range.first).replace(Regex("[-:|•]+$"), "").trim()
                val label = if (beforeUrl.length in 2..64) beforeUrl else "Group $slug"
                existing.add(FbGroupItem(id = slug, name = label, url = normUrl))
                added++
            }
        }
        if (added > 0) saveAll(ctx, existing)
        return added
    }

    @Synchronized
    fun mergeScrapedGroups(ctx: Context, pairs: List<Pair<String, String>>): Int {
        val existing = loadAll(ctx)
        val seenIds = existing.map { it.id.lowercase() }.toHashSet()
        var added = 0

        for ((rawName, rawUrl) in pairs) {
            val slug = extractGroupId(rawUrl)
            if (slug.isBlank() || slug.lowercase() in setOf("feed", "discover", "joins", "create", "notifications", "search", "categories")) {
                continue
            }
            val normUrl = "https://m.facebook.com/groups/$slug/"
            if (seenIds.add(slug.lowercase())) {
                val cleanName = rawName.replace(Regex("\\s+"), " ").trim().ifBlank { "Group $slug" }.take(64)
                existing.add(FbGroupItem(id = slug, name = cleanName, url = normUrl))
                added++
            }
        }
        if (added > 0) saveAll(ctx, existing)
        return added
    }

    fun extractGroupId(url: String): String {
        val m = Regex("facebook\\.com/groups/([a-zA-Z0-9._-]+)", RegexOption.IGNORE_CASE).find(url)
        return m?.groupValues?.get(1)?.trim('/').orEmpty()
    }
}
