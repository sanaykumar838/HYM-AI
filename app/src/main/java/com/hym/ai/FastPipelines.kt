package com.hym.ai

import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import org.json.JSONObject

data class PipelineResult(
    val handled: Boolean,
    val success: Boolean,
    val summary: String,
    val fallbackUiGoal: String = "",
    val autoStopOnSend: Boolean = false
)

object FastPipelines {

    suspend fun sendWhatsAppDirect(
        service: HymAccessibilityService,
        contact: String,
        contactAlt: String,
        message: String
    ): PipelineResult {
        if (contact.isBlank() || message.isBlank()) {
            return PipelineResult(true, false, "Missing contact or message.")
        }
        return deliverWhatsAppMessage(service, contact, contactAlt, message, "Tool")
    }

    suspend fun run(service: HymAccessibilityService, route: JSONObject, rawGoal: String): PipelineResult {
        return when (route.optString("pipeline").trim().lowercase()) {
            "yt_to_whatsapp" -> runYtToWhatsApp(service, route)
            "yt_play" -> runYtPlay(service, route)
            "whatsapp_msg" -> runWhatsAppMsg(service, route)
            "app_search" -> runAppSearch(service, route, rawGoal)
            "open_app" -> {
                val app = route.optString("app").trim()
                if (app.isEmpty()) return PipelineResult(false, false, "", rawGoal)
                service.showHud("Opening $app...")
                val res = service.openApp(app)
                val ok = res.startsWith("Launched")
                ConfigStore.log("[PIPELINE] open_app -> $res")
                PipelineResult(true, ok, res)
            }
            "playstore_search" -> {
                val q = route.optString("query").trim()
                service.showHud("Play Store: $q")
                val ok = NativeTools.searchPlayStore(service, q)
                ConfigStore.log("[PIPELINE] playstore_search '$q' -> $ok")
                PipelineResult(true, ok, "Opened Play Store for $q")
            }
            "web_search" -> {
                val q = route.optString("query").trim()
                service.showHud("Google: $q")
                val ok = NativeTools.webSearch(service, q)
                ConfigStore.log("[PIPELINE] web_search '$q' -> $ok")
                PipelineResult(true, ok, "Opened Google search for $q")
            }
            "dial" -> {
                val contact = route.optString("contact").trim()
                val alt = route.optString("contact_alt").trim()
                var phone = route.optString("phone").trim()
                if (phone.isEmpty() && contact.isNotEmpty()) {
                    phone = NativeTools.findBestContact(service, contact, alt)?.phone.orEmpty()
                }
                if (phone.isEmpty()) {
                    return PipelineResult(true, false, "Contact not found for call.")
                }
                service.showHud("Dialing $phone...")
                val ok = NativeTools.dialNumber(service, phone)
                PipelineResult(true, ok, "Dialer opened: $phone")
            }
            "alarm" -> {
                val h = route.optInt("hour", 7)
                val m = route.optInt("minute", 0)
                val label = route.optString("label", "")
                service.showHud("Setting alarm $h:$m...")
                val ok = NativeTools.setAlarm(service, h, m, label)
                PipelineResult(true, ok, "Alarm setup opened.")
            }
            else -> PipelineResult(false, false, "", rawGoal)
        }
    }

    private suspend fun runYtToWhatsApp(service: HymAccessibilityService, route: JSONObject): PipelineResult {
        val query = route.optString("query").trim()
        val index = route.optInt("index", 1).coerceIn(1, 8)
        val contact = route.optString("contact").trim()
        val contactAlt = route.optString("contact_alt").trim()
        val extraText = route.optString("message").trim()

        if (query.isEmpty() || contact.isEmpty()) return PipelineResult(false, false, "")

        service.showHud("YT: Searching '$query'...")
        HymForegroundService.updateGuard(service, "Fetching YouTube #$index for $query")
        val videos = NativeTools.fetchYouTubeVideos(query)
        if (videos.isEmpty()) {
            ConfigStore.log("[PIPELINE] YT fetch returned empty -> fallback to UI.")
            return PipelineResult(false, false, "")
        }

        val picked = videos[(index - 1).coerceIn(0, videos.lastIndex)]
        ConfigStore.log("[PIPELINE] Picked YT #$index: \"${picked.title}\" -> ${picked.url}")

        val finalMsg = if (extraText.isNotEmpty() && !extraText.contains(picked.url)) {
            "$extraText\n${picked.url}"
        } else {
            picked.url
        }
        return deliverWhatsAppMessage(service, contact, contactAlt, finalMsg, "YT #$index")
    }

    private suspend fun runYtPlay(service: HymAccessibilityService, route: JSONObject): PipelineResult {
        val query = route.optString("query").trim()
        val index = route.optInt("index", 1).coerceIn(1, 8)
        if (query.isEmpty()) return PipelineResult(false, false, "")

        service.showHud("YT: Searching '$query'...")
        val videos = NativeTools.fetchYouTubeVideos(query)
        if (videos.isEmpty()) {
            val enc = Uri.encode(query)
            service.openUrl("https://www.youtube.com/results?search_query=$enc")
            return PipelineResult(true, true, "Opened YouTube search page.")
        }
        val picked = videos[(index - 1).coerceIn(0, videos.lastIndex)]
        ConfigStore.log("[PIPELINE] Playing YT #$index: \"${picked.title}\" -> ${picked.url}")
        service.showHud("Playing #$index...")
        service.openUrl(picked.url)
        return PipelineResult(true, true, "Playing: ${picked.title}")
    }

    private suspend fun runWhatsAppMsg(service: HymAccessibilityService, route: JSONObject): PipelineResult {
        val contact = route.optString("contact").trim()
        val contactAlt = route.optString("contact_alt").trim()
        val msg = route.optString("message").trim()
        if (contact.isEmpty() || msg.isEmpty()) return PipelineResult(false, false, "")
        return deliverWhatsAppMessage(service, contact, contactAlt, msg, "WhatsApp")
    }

    private suspend fun deliverWhatsAppMessage(
        service: HymAccessibilityService,
        contact: String,
        contactAlt: String,
        message: String,
        tag: String
    ): PipelineResult {
        service.showHud("Contact: Finding $contact...")
        val match = NativeTools.findBestContact(service, contact, contactAlt)

        if (match == null) {
            ConfigStore.log("[PIPELINE] Contact '$contact' not in phonebook -> handing to WA UI.")
            service.setClipboardSafe(message)
            service.openApp("whatsapp")
            delay(1600)
            val fallback = "We are in WhatsApp. Search for '$contact' (or '$contactAlt'), open their chat, tap_and_paste the message ONCE, tap Send ONCE, and immediately return done."
            return PipelineResult(false, false, "Contact not in phonebook", fallback, autoStopOnSend = true)
        }

        ConfigStore.log("[PIPELINE] Contact matched: ${match.name} (${match.phone})")
        service.showHud("WA: Opening ${match.name}...")
        HymForegroundService.updateGuard(service, "$tag -> Opening WhatsApp (${match.name})")

        val opened = NativeTools.openWhatsAppChat(service, match.phone, message)
        if (!opened) return PipelineResult(true, false, "Failed to launch WhatsApp.")

        service.showHud("WA: Clicking Send...")
        val sent = waitAndClickWhatsAppSend(service)
        return if (sent) {
            ConfigStore.log("[PIPELINE] SUCCESS: Message sent to ${match.name}!")
            PipelineResult(true, true, "Sent to ${match.name}!")
        } else {
            ConfigStore.log("[PIPELINE] Send button not auto-clicked -> handing to UI finish.")
            val fallback = "WhatsApp chat with ${match.name} is open with the message ready. Tap the Send button ONCE to send it, then immediately return done."
            PipelineResult(false, false, "Need UI tap for Send", fallback, autoStopOnSend = true)
        }
    }

    private suspend fun waitAndClickWhatsAppSend(service: HymAccessibilityService): Boolean {
        val dm = service.resources.displayMetrics
        val sh = dm.heightPixels.coerceAtLeast(1)

        for (attempt in 1..20) {
            delay(350)
            val root = ScreenReader.findTargetRoot(service) ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") continue

            val sendNode = findWhatsAppSendNode(root, sh)
            if (sendNode != null) {
                delay(250)
                val clicked = sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) {
                    val r = Rect()
                    sendNode.getBoundsInScreen(r)
                    service.tapHuman(r)
                }
                ConfigStore.log("[PIPELINE] Clicked WhatsApp Send (attempt $attempt, direct=$clicked)")
                delay(750)
                val postRoot = ScreenReader.findTargetRoot(service)
                val sendGone = postRoot == null || findWhatsAppSendNode(postRoot, sh) == null
                val inputCleared = postRoot != null && !hasWhatsAppTypedText(postRoot)
                if (sendGone || inputCleared) return true

                delay(450)
                val postRoot2 = ScreenReader.findTargetRoot(service)
                if (postRoot2 == null || findWhatsAppSendNode(postRoot2, sh) == null || !hasWhatsAppTypedText(postRoot2)) {
                    return true
                }
                val retryNode = findWhatsAppSendNode(postRoot2, sh)
                if (retryNode != null) {
                    val r2 = Rect()
                    retryNode.getBoundsInScreen(r2)
                    service.tapHuman(r2)
                    delay(650)
                    return true
                }
            }
        }
        return false
    }

    fun hasWhatsAppTypedText(root: AccessibilityNodeInfo): Boolean {
        val hints = setOf("message", "type a message", "বার্তা", "মেসেজ")
        var hasText = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 28 || hasText) return
            if (n.isVisibleToUser) {
                val rid = n.viewIdResourceName?.lowercase().orEmpty()
                val isEntry = rid.endsWith(":id/entry") || rid.endsWith("/entry") ||
                    (n.isEditable && (n.className?.toString()?.contains("EditText") == true))
                if (isEntry) {
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val hint = n.hintText?.toString()?.trim().orEmpty()
                    if (txt.isNotEmpty() && txt != hint && txt.lowercase() !in hints) {
                        hasText = true
                        return
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return hasText
    }

    private fun findWhatsAppSendNode(root: AccessibilityNodeInfo, screenH: Int): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || found != null) return
            if (n.isVisibleToUser) {
                val rid = n.viewIdResourceName?.lowercase().orEmpty()
                val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val r = Rect()
                n.getBoundsInScreen(r)
                val inLowerArea = r.centerY() > (screenH * 0.42f)

                if (rid.endsWith(":id/send") || rid.endsWith("/send")) {
                    found = n
                    return
                }
                if (inLowerArea && n.isClickable && (desc == "send" || desc == "পাঠান")) {
                    found = n
                    return
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return found
    }

    private suspend fun runAppSearch(
        service: HymAccessibilityService,
        route: JSONObject,
        rawGoal: String
    ): PipelineResult {
        val app = route.optString("app").trim().lowercase()
        val query = route.optString("query").trim()
        if (query.isEmpty()) return PipelineResult(false, false, "", rawGoal)

        if (app.contains("youtube") || app == "yt") {
            val enc = Uri.encode(query)
            service.showHud("YT Search: $query")
            service.openUrl("https://www.youtube.com/results?search_query=$enc")
            return PipelineResult(true, true, "Opened YouTube search: $query")
        }
        if (app.contains("play")) {
            service.showHud("Play Store: $query")
            NativeTools.searchPlayStore(service, query)
            return PipelineResult(true, true, "Opened Play Store: $query")
        }
        if (app.contains("chrome") || app.contains("google")) {
            service.showHud("Google: $query")
            NativeTools.webSearch(service, query)
            return PipelineResult(true, true, "Opened Google: $query")
        }

        service.showHud("Opening $app...")
        val launchRes = service.openApp(app)
        if (!launchRes.startsWith("Launched")) {
            return PipelineResult(true, false, launchRes)
        }

        service.showHud("Finding Search bar...")
        var searchClicked = false
        for (attempt in 1..12) {
            delay(380)
            val root = ScreenReader.findTargetRoot(service) ?: continue
            val existingInput = service.findInputNode(root, null)
            if (existingInput != null && attempt >= 2) {
                searchClicked = true
                break
            }
            val searchBtn = findSearchTriggerNode(root, service.resources.displayMetrics.heightPixels)
            if (searchBtn != null) {
                val ok = searchBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!ok) {
                    val r = Rect()
                    searchBtn.getBoundsInScreen(r)
                    service.tapHuman(r)
                }
                ConfigStore.log("[PIPELINE] Clicked Search icon in $app (attempt $attempt)")
                searchClicked = true
                delay(700)
                break
            }
        }

        if (!searchClicked) {
            val fbGoal = "We opened $app. Tap the Search icon, type '$query' and submit search, then return done."
            return PipelineResult(false, false, "Handing search to UI/OCR agent", fbGoal)
        }

        service.showHud("Searching '$query'...")
        for (attempt in 1..6) {
            val root = ScreenReader.findTargetRoot(service)
            val input = root?.let { service.findInputNode(it, null) }
            if (input != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
                }
                var typed = input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (!typed) {
                    service.setClipboardSafe(query)
                    delay(120)
                    typed = input.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
                if (typed) {
                    delay(350)
                    var submitted = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        submitted = input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                    ConfigStore.log("[PIPELINE] Typed '$query' in $app (IME_ENTER=$submitted)")
                    if (submitted) {
                        delay(800)
                        return PipelineResult(true, true, "Searched '$query' in $app!")
                    }
                    delay(500)
                    val sugRoot = ScreenReader.findTargetRoot(service)
                    val sug = sugRoot?.let { findMatchingSuggestion(it, query, input) }
                    if (sug != null) {
                        if (!sug.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            val r = Rect()
                            sug.getBoundsInScreen(r)
                            service.tapHuman(r)
                        }
                        ConfigStore.log("[PIPELINE] Tapped search suggestion for '$query'")
                        return PipelineResult(true, true, "Searched '$query' in $app!")
                    }
                    val fbGoal = "We typed '$query' in $app search box. Tap the matching search suggestion or search button to show results, then return done."
                    return PipelineResult(false, false, "Need UI tap to submit", fbGoal)
                }
            }
            delay(350)
        }

        val fbGoal = "We are in $app. Type '$query' into search and submit search, then return done."
        return PipelineResult(false, false, "Handing to UI/OCR agent", fbGoal)
    }

    private fun findSearchTriggerNode(root: AccessibilityNodeInfo, screenH: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30) return
            if (n.isVisibleToUser && n.isClickable) {
                val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
                val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val rid = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
                val r = Rect()
                n.getBoundsInScreen(r)
                val topZone = r.centerY() <= (screenH * 0.22f)
                val bottomZone = r.centerY() >= (screenH * 0.85f)

                var score = 0
                if (desc == "search" || desc == "search facebook" || desc == "search and explore" || desc == "সার্চ" || desc == "খুঁজুন") {
                    score = 100
                } else if (txt == "search" || txt == "সার্চ" || desc.startsWith("search ")) {
                    score = 85
                } else if (rid.contains("search") && (topZone || bottomZone)) {
                    score = 75
                }
                if (topZone && score > 0) score += 15
                if (score > bestScore) {
                    bestScore = score
                    best = n
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best
    }

    private fun findMatchingSuggestion(
        root: AccessibilityNodeInfo,
        query: String,
        inputNode: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        val inRect = Rect()
        inputNode.getBoundsInScreen(inRect)
        val qLow = query.lowercase()
        var found: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 28 || found != null) return
            if (n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top >= inRect.bottom - 5 && r.height() in 30..240) {
                    val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    if (txt.contains(qLow) || desc.contains(qLow)) {
                        var target: AccessibilityNodeInfo? = n
                        var hops = 0
                        while (target != null && !target.isClickable && hops < 3) {
                            target = target.parent
                            hops++
                        }
                        found = target ?: n
                        return
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return found
    }
}
