package com.hym.ai

import kotlinx.coroutines.delay

data class CollectResult(
    val items: List<String>,
    val formattedText: String,
    val scrollsDone: Int
)

object ListCollector {

    private val NOISE_EXACT = setOf(
        "groups", "your groups", "groups you manage", "groups you've joined", "groups you joined",
        "pinned", "pinned groups", "other", "other groups", "see all", "sort", "search", "discover",
        "for you", "posts", "events", "notifications", "home", "menu", "back", "visit", "joined",
        "join", "create", "settings", "feed", "reels", "watch", "marketplace", "friends", "profile",
        "more", "all", "new", "recent", "top", "filter", "view", "open", "share", "like", "comment",
        "সব দেখুন", "আপনার গ্রুপ", "গ্রুপ", "সার্চ", "মেনু", "হোম", "পিন করা"
    )

    private val NOISE_REGEXES = listOf(
        Regex("^\\d{1,2}:\\d{2}(\\s?[ap]m)?$", RegexOption.IGNORE_CASE),
        Regex("^\\d+(\\.\\d+)?[kmb]?\\s*(members?|posts?|new|unread|notifications?|views?|likes?|comments?)", RegexOption.IGNORE_CASE),
        Regex("^(last active|updated|active|posted|public group|private group|secret group).*", RegexOption.IGNORE_CASE),
        Regex("^\\d+\\s*(m|h|d|w|hr|hrs|min|mins|sec|days?|hours?|weeks?|months?)\\s*(ago)?$", RegexOption.IGNORE_CASE),
        Regex("^(4g|5g|lte|volte|wi-?fi|\\d{1,3}%)$", RegexOption.IGNORE_CASE),
        Regex("^[\\p{Punct}\\d\\s•·|]+$")
    )

    suspend fun scrollAndCollect(
        service: HymAccessibilityService,
        maxScrolls: Int,
        sortAz: Boolean,
        filterHint: String,
        onStatus: (String) -> Unit
    ): CollectResult {
        val scrolls = maxScrolls.coerceIn(2, 18)
        val rawMap = LinkedHashMap<String, String>()
        var noNewStreak = 0
        var scrollsDone = 0

        for (i in 0..scrolls) {
            if (!AgentEngine.isRunning) break
            while (AgentEngine.isPaused && AgentEngine.isRunning) delay(300)
            if (!AgentEngine.isRunning) break

            onStatus("Collecting list (${rawMap.size} items, page ${i + 1})...")
            val snap = ScreenReader.captureUi(service, maxElements = 55)
            if (snap.privacyReason != null) {
                ConfigStore.log("[COLLECT] Stopped by Privacy Shield: ${snap.privacyReason}")
                break
            }

            val pageTexts = ArrayList<String>()
            // 1. Collect from Accessibility DOM (ignore top header & bottom nav bars)
            for (el in snap.elements.values) {
                if (el.yPct in 12..91 && el.label.isNotBlank()) {
                    pageTexts.add(el.label)
                }
            }

            // 2. Always supplement with Offline ML Kit OCR on sparse/canvas apps or when few DOM texts exist
            if (pageTexts.size < 6 || AppPlaybooks.isSparseCanvasApp(snap.activePackage)) {
                val ocrLines = OcrEngine.recognizeScreen(service, maxHeight = 1100)
                for (o in ocrLines) {
                    if (o.yPct in 12..91 && o.text.isNotBlank()) {
                        pageTexts.add(o.text)
                    }
                }
            }

            var newlyAdded = 0
            for (raw in pageTexts) {
                // Split pipe-merged labels from ScreenReader
                val parts = raw.split(" | ")
                for (part in parts) {
                    val cleaned = part.replace(Regex("\\s+"), " ").trim()
                    if (!isLikelyNoise(cleaned)) {
                        val normKey = cleaned.lowercase()
                        if (!rawMap.containsKey(normKey)) {
                            rawMap[normKey] = cleaned
                            newlyAdded++
                        }
                    }
                }
            }

            ConfigStore.log("[COLLECT] Page ${i + 1}: +$newlyAdded new (total=${rawMap.size})")

            if (i > 0 && newlyAdded == 0) {
                noNewStreak++
                if (noNewStreak >= 2) {
                    ConfigStore.log("[COLLECT] Reached end of list after $scrollsDone scrolls.")
                    break
                }
            } else {
                noNewStreak = 0
            }

            if (i < scrolls) {
                service.swipeHuman(500, 770, 500, 260)
                scrollsDone++
                delay(1150)
            }
        }

        var finalList = rawMap.values.toList()

        // Optional 1-call Fast AI cleanup to strip leftover subtitles/metadata cleanly
        if (finalList.size >= 3 && filterHint.isNotBlank() && ConfigStore.hasAnyKey(service)) {
            onStatus("Cleaning ${finalList.size} items...")
            val aiCleaned = AiClient.cleanCollectedList(service, finalList, filterHint, sortAz)
            if (aiCleaned.isNotEmpty()) {
                finalList = aiCleaned
            }
        }

        // Deduplicate & enforce A-Z sort in code (100% reliable)
        val dedup = LinkedHashMap<String, String>()
        for (item in finalList) {
            val c = item.trim()
            if (c.length >= 2) dedup.putIfAbsent(c.lowercase(), c)
        }
        val ordered = if (sortAz) {
            dedup.values.sortedWith(compareBy { it.lowercase() })
        } else {
            dedup.values.toList()
        }

        val formatted = if (ordered.isEmpty()) {
            ""
        } else {
            ordered.mapIndexed { idx, name -> "${idx + 1}. $name" }.joinToString("\n")
        }

        ConfigStore.log("[COLLECT] Final clean count: ${ordered.size} (sortAZ=$sortAz)")
        return CollectResult(ordered, formatted, scrollsDone)
    }

    private fun isLikelyNoise(s: String): Boolean {
        if (s.length < 3 || s.length > 78) return true
        val low = s.lowercase()
        if (low in NOISE_EXACT) return true
        if (low.startsWith("search ") || low.startsWith("filter ")) return true
        if (low.contains("new post") || low.contains("posts a day") || low.contains("posts a week")) return true
        if (low.contains("unread") || low.contains("members") || low.contains("member")) return true
        if (NOISE_REGEXES.any { it.matches(s) }) return true
        return false
    }
}
