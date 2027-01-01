package com.hym.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class YtVideo(val title: String, val channel: String, val length: String, val url: String)
data class ContactMatch(val name: String, val phone: String)

object NativeTools {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun fetchYouTubeVideos(query: String): List<YtVideo> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return try {
            val enc = URLEncoder.encode(q, "UTF-8")
            val url = "https://www.youtube.com/results?search_query=$enc&hl=en"
            val req = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "CONSENT=YES+cb.20210328-17-p0.en+FX+667")
                .get()
                .build()

            val html = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
            parseYtInitialData(html)
        } catch (e: Exception) {
            ConfigStore.log("YT fetch err: ${e.message}")
            emptyList()
        }
    }

    private fun parseYtInitialData(html: String): List<YtVideo> {
        val out = ArrayList<YtVideo>()
        val seenIds = HashSet<String>()

        val markers = listOf("var ytInitialData = ", "window[\"ytInitialData\"] = ", "ytInitialData = ")
        var jsonStr: String? = null
        for (m in markers) {
            val idx = html.indexOf(m)
            if (idx != -1) {
                val start = html.indexOf('{', idx + m.length)
                if (start != -1) {
                    jsonStr = extractBalancedObject(html, start)
                    if (jsonStr != null) break
                }
            }
        }

        if (jsonStr != null) {
            try {
                val root = JSONObject(jsonStr)
                walkForVideoRenderers(root, out, seenIds, 0)
            } catch (_: Exception) {
            }
        }

        if (out.isEmpty()) {
            val rx = Regex("\"videoRenderer\":\\{\"videoId\":\"([a-zA-Z0-9_-]{11})\".*?\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\"")
            for (m in rx.findAll(html)) {
                val vid = m.groupValues[1]
                val title = m.groupValues[2].replace("\\u0026", "&").replace("\\\"", "\"")
                if (seenIds.add(vid)) {
                    out.add(YtVideo(title, "YouTube", "", "https://youtu.be/$vid"))
                    if (out.size >= 8) break
                }
            }
        }
        return out
    }

    private fun walkForVideoRenderers(node: Any?, out: MutableList<YtVideo>, seen: MutableSet<String>, depth: Int) {
        if (node == null || depth > 28 || out.size >= 10) return
        when (node) {
            is JSONObject -> {
                if (node.has("adSlotRenderer") || node.has("promotedSparklesWebRenderer")) return
                if (node.has("videoRenderer")) {
                    val vr = node.optJSONObject("videoRenderer")
                    if (vr != null) {
                        val vid = vr.optString("videoId")
                        if (vid.length == 11 && seen.add(vid)) {
                            val title = readYtText(vr.optJSONObject("title")).ifBlank { "Untitled Video" }
                            val channel = readYtText(vr.optJSONObject("ownerText"))
                                .ifBlank { readYtText(vr.optJSONObject("longBylineText")) }
                                .ifBlank { "Channel" }
                            val len = readYtText(vr.optJSONObject("lengthText")).ifBlank { "" }
                            out.add(YtVideo(title.take(75), channel.take(32), len.take(12), "https://youtu.be/$vid"))
                        }
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext() && out.size < 10) {
                    val k = keys.next()
                    if (k == "adSlots" || k == "topbar" || k == "responseContext") continue
                    walkForVideoRenderers(node.opt(k), out, seen, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (out.size >= 10) break
                    walkForVideoRenderers(node.opt(i), out, seen, depth + 1)
                }
            }
        }
    }

    private fun readYtText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText", "")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim()
    }

    private fun extractBalancedObject(src: String, startIdx: Int): String? {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in startIdx until src.length) {
            val ch = src[i]
            if (inStr) {
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return src.substring(startIdx, i + 1)
                    }
                }
            }
        }
        return null
    }

    fun findBestContact(ctx: Context, primary: String, alt: String = ""): ContactMatch? {
        // Check saved Nickname Memory first (e.g. "Boss" -> "017xxxxxxxx" or "Rahim")
        val aliasVal = MemoryStore.resolveAlias(ctx, primary) ?: MemoryStore.resolveAlias(ctx, alt)
        if (!aliasVal.isNullOrBlank()) {
            val digitsOnly = aliasVal.replace(Regex("[^0-9+]"), "")
            if (digitsOnly.length >= 10) {
                return ContactMatch(primary.ifBlank { alt }, digitsOnly)
            }
        }

        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val honorifics = setOf("vai", "bhai", "bhaiye", "bro", "sir", "apu", "ke", "ভাই", "আপু", "কে")
        val queries = listOfNotNull(primary, alt, aliasVal)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (queries.isEmpty()) return null

        val expandedQueries = ArrayList<String>(queries)
        for (q in queries) {
            val stripped = q.split(Regex("\\s+")).filter { it !in honorifics }.joinToString(" ").trim()
            if (stripped.isNotEmpty() && stripped !in expandedQueries) {
                expandedQueries.add(stripped)
            }
        }

        var bestMatch: ContactMatch? = null
        var bestScore = -1

        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    if (name.isEmpty() || num.isEmpty()) continue
                    val lowName = name.lowercase()
                    var score = 0
                    for (q in expandedQueries) {
                        if (lowName == q) {
                            score = maxOf(score, 100)
                        } else if (lowName.startsWith(q)) {
                            score = maxOf(score, 85)
                        } else if (lowName.contains(q)) {
                            score = maxOf(score, 70)
                        } else {
                            val tokens = q.split(Regex("\\s+")).filter { it.length >= 2 }
                            if (tokens.isNotEmpty() && tokens.all { lowName.contains(it) }) {
                                score = maxOf(score, 60)
                            }
                        }
                    }
                    if (score > bestScore && score > 0) {
                        bestScore = score
                        bestMatch = ContactMatch(name, num)
                        if (score == 100) break
                    }
                }
            }
        } catch (e: Exception) {
            ConfigStore.log("Contact lookup err: ${e.message}")
        }
        return bestMatch
    }

    fun openWhatsAppChat(ctx: Context, rawPhone: String, message: String): Boolean {
        val cleaned = normalizePhoneForWhatsApp(rawPhone)
        if (cleaned.length < 7) return false
        return try {
            val encMsg = Uri.encode(message)
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$cleaned&text=$encMsg")
            val pm = ctx.packageManager
            val waPkg = when {
                isPackageInstalled(pm, "com.whatsapp") -> "com.whatsapp"
                isPackageInstalled(pm, "com.whatsapp.w4b") -> "com.whatsapp.w4b"
                else -> null
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (waPkg != null) setPackage(waPkg)
            }
            ctx.startActivity(intent)
            true
        } catch (e: Exception) {
            ConfigStore.log("WA chat err: ${e.message}")
            false
        }
    }

    private fun normalizePhoneForWhatsApp(raw: String): String {
        val trimmed = raw.trim()
        val hasPlus = trimmed.startsWith("+")
        val digits = trimmed.replace(Regex("[^0-9]"), "")
        return when {
            hasPlus -> digits
            digits.startsWith("00") -> digits.drop(2)
            digits.length == 11 && digits.startsWith("01") -> "88$digits"
            digits.length == 10 && digits.startsWith("1") -> "880$digits"
            else -> digits
        }
    }

    fun searchPlayStore(ctx: Context, query: String): Boolean {
        return try {
            val enc = Uri.encode(query.trim())
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$enc&c=apps")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun webSearch(ctx: Context, query: String): Boolean {
        return try {
            val enc = Uri.encode(query.trim())
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$enc")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun dialNumber(ctx: Context, phone: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${phone.trim()}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String): Boolean {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean {
        return try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }
}
