package com.hym.ai

import android.content.Intent
import android.graphics.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

object AgentEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    private var resumedFreshFlag: Boolean = false

    private val CHAT_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "com.facebook.orca"
    )

    val isRunning: Boolean
        get() = currentJob?.isActive == true

    fun togglePause(service: HymAccessibilityService?) {
        if (!isRunning) return
        if (isPaused) {
            resume(service)
        } else {
            pause(service, "Paused by user (tap RESUME)")
        }
    }

    fun pause(service: HymAccessibilityService?, reason: String) {
        isPaused = true
        ConfigStore.log("[PAUSE] $reason")
        service?.showHud("⏸ $reason", paused = true)
    }

    fun resume(service: HymAccessibilityService?) {
        isPaused = false
        resumedFreshFlag = true
        ConfigStore.log("[RESUME] Refreshing screen state...")
        service?.showHud("▶ Resuming...", paused = false)
    }

    fun executePreparedRoute(
        service: HymAccessibilityService,
        route: JSONObject,
        rawGoal: String,
        chatMsgId: Long = -1L
    ) {
        stop(service)
        isPaused = false
        resumedFreshFlag = false
        val pipeName = route.optString("pipeline", "ui_agent").lowercase()

        // Direct handoff to HYM Built-in Facebook Campaign Browser!
        if (pipeName == "fb_group_campaign") {
            val postPrompt = route.optString("post_prompt").ifBlank {
                route.optString("message").ifBlank { route.optString("clean_goal", rawGoal) }
            }
            val batchCount = route.optInt("batch_count", 6).coerceIn(1, 12)
            ConfigStore.log("=== LAUNCHING FB CAMPAIGN BROWSER (batch=$batchCount) ===")
            val intent = Intent(service, FbBrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(FbBrowserActivity.EXTRA_AUTO_PROMPT, postPrompt)
                putExtra(FbBrowserActivity.EXTRA_AUTO_BATCH, batchCount)
                putExtra(FbBrowserActivity.EXTRA_CHAT_MSG_ID, chatMsgId)
            }
            service.startActivity(intent)
            return
        }

        HymForegroundService.startGuard(service, "Running: ${rawGoal.take(36)}")
        TraceStore.startRun(rawGoal)

        currentJob = scope.launch {
            try {
                val tStart = System.currentTimeMillis()
                ConfigStore.log("=== EXEC (v4.0 X-Ray Agent) [$pipeName]: $rawGoal ===")
                service.showHud("Starting $pipeName...", paused = false)

                // Smart wait until HYM AI finishes moving to background (max 1.2s)
                for (w in 1..6) {
                    delay(200)
                    val curPkg = ScreenReader.findTargetRoot(service)?.packageName?.toString().orEmpty()
                    if (curPkg.isNotEmpty() && curPkg != "com.hym.ai") break
                }

                val planSteps = ArrayList<String>()
                val stepsArr = route.optJSONArray("steps")
                if (stepsArr != null) {
                    for (i in 0 until stepsArr.length()) {
                        val s = stepsArr.optString(i).trim()
                        if (s.isNotEmpty()) planSteps.add(s)
                    }
                }

                var uiGoal = route.optString("clean_goal").ifBlank { rawGoal }
                var autoStopOnSend = false

                if (pipeName != "ui_agent") {
                    val res = FastPipelines.run(service, route, rawGoal)
                    if (res.handled) {
                        val totalSec = (System.currentTimeMillis() - tStart) / 1000.0
                        val badge = if (res.success) "Done!" else "Notice: ${res.summary.take(26)}"
                        ConfigStore.log("=== FINISHED (${"%.1f".format(totalSec)}s): ${res.summary} ===")
                        TraceStore.finishRun(res.summary)
                        if (chatMsgId != -1L) {
                            ChatManager.updatePlanState(service, chatMsgId, if (res.success) "done" else "failed")
                        }
                        ChatManager.postSystemReport(
                            service,
                            if (res.success) "✅ কাজ শেষ (${"%.1f".format(totalSec)}s): ${res.summary}" else "⚠️ ${res.summary}"
                        )
                        service.showHud(badge, paused = false)
                        delay(1800)
                        service.hideHud()
                        HymForegroundService.stopGuard(service)
                        return@launch
                    } else if (res.fallbackUiGoal.isNotBlank()) {
                        uiGoal = res.fallbackUiGoal
                        autoStopOnSend = res.autoStopOnSend
                    }
                }

                val uiReport = runSuperAgentLoop(service, uiGoal, planSteps, autoStopOnSend)
                TraceStore.finishRun(if (uiReport.first) "Done: ${uiReport.second}" else "Stopped / Incomplete")
                if (chatMsgId != -1L) {
                    ChatManager.updatePlanState(service, chatMsgId, if (uiReport.first) "done" else "failed")
                }
                if (uiReport.first) {
                    ChatManager.postSystemReport(service, uiReport.second.ifBlank { "✅ টাস্ক সম্পন্ন হয়েছে!" })
                }
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (_: CancellationException) {
                ConfigStore.log("[STOPPED] Cancelled by user.")
                TraceStore.finishRun("Cancelled by user")
                if (chatMsgId != -1L) ChatManager.updatePlanState(service, chatMsgId, "cancelled")
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (e: Exception) {
                ConfigStore.log("[ERROR] ${e.message}")
                TraceStore.finishRun("Error: ${e.message}")
                if (chatMsgId != -1L) ChatManager.updatePlanState(service, chatMsgId, "failed")
                ChatManager.postSystemReport(service, "⚠️ এরর: ${e.message?.take(120)}")
                service.showHud("Err: ${e.message?.take(30)}", paused = false)
                delay(2400)
                service.hideHud()
                HymForegroundService.stopGuard(service)
            }
        }
    }

    fun stop(service: HymAccessibilityService?) {
        isPaused = false
        currentJob?.cancel()
        currentJob = null
        service?.hideHud()
        if (service != null) {
            HymForegroundService.stopGuard(service)
        }
    }

    private fun isSendButton(el: UiElement): Boolean {
        val rid = el.resId.lowercase()
        val lbl = el.label.trim().lowercase()
        return rid == "send" ||
            rid.endsWith("_send") ||
            rid == "send_button" ||
            lbl == "send" ||
            lbl == "পাঠান"
    }

    private suspend fun waitIfPaused() {
        while (isPaused && isRunning) {
            delay(300)
        }
    }

    private fun formatChecklist(steps: List<String>, activeIdx: Int): String {
        if (steps.isEmpty()) return ""
        return steps.mapIndexed { idx, s ->
            val mark = when {
                idx < activeIdx -> "[✓]"
                idx == activeIdx -> "[>]"
                else -> "[ ]"
            }
            "$mark $s"
        }.joinToString(" | ")
    }

    private fun formatScratchpadSummary(pad: Map<String, String>): String {
        if (pad.isEmpty()) return ""
        return pad.entries.joinToString("; ") { (k, v) ->
            val preview = if (v.length > 90) "${v.take(80).replace("\n", ", ")}... (${v.lines().size} lines)" else v.replace("\n", ", ")
            "$k=$preview"
        }
    }

    private fun expandPlaceholders(raw: String, pad: Map<String, String>): String {
        var out = raw
        for ((k, v) in pad) {
            out = out.replace("@$k", v)
        }
        return out
    }

    private suspend fun runSuperAgentLoop(
        service: HymAccessibilityService,
        goal: String,
        checklist: List<String>,
        autoStopOnSend: Boolean
    ): Pair<Boolean, String> {
        val maxSteps = ConfigStore.getMaxSteps(service)
        val visionAllowed = ConfigStore.isVisionEnabled(service)
        val history = ArrayList<String>()
        val uiSigs = ArrayList<String>()
        val scratchpad = LinkedHashMap<String, String>()

        var checklistIdx = 0
        var memory = ""
        var lastFeedback = ""
        var prevSig = ""
        var lastActDesc = ""
        var messageSentAlready = false
        var lastReplanStep = -5
        var forceOcrNext = false
        var finalSummary = "✅ টাস্ক সম্পন্ন হয়েছে!"

        if (checklist.isNotEmpty()) {
            ConfigStore.log("[CHECKLIST] ${checklist.joinToString(" -> ")}")
        }

        for (step in 1..maxSteps) {
            if (!isRunning) return Pair(false, "")
            waitIfPaused()
            if (!isRunning) return Pair(false, "")

            if (resumedFreshFlag) {
                resumedFreshFlag = false
                uiSigs.clear()
                prevSig = ""
                lastFeedback = "User manually resumed here. Inspect the fresh screen carefully before acting."
            }

            val t0 = System.currentTimeMillis()
            var snap = ScreenReader.captureUi(service, maxElements = 42)

            if (snap.privacyReason != null) {
                pause(service, "🛡️ ${snap.privacyReason} — tap RESUME after leaving")
                waitIfPaused()
                continue
            }

            val needsAutoOcr = forceOcrNext ||
                snap.elements.size < 8 ||
                AppPlaybooks.isSparseCanvasApp(snap.activePackage)
            if (needsAutoOcr) {
                forceOcrNext = false
                service.showHud("[$step] 👁 Offline OCR...", paused = false)
                snap = OcrEngine.enrichSnapshot(service, snap, maxTotal = 46)
            }

            val uiMs = System.currentTimeMillis() - t0
            val changedStatus = when {
                step == 1 -> "START"
                prevSig.isEmpty() -> "FRESH"
                snap.signature == prevSig -> "NO (STUCK)"
                else -> "YES"
            }

            if (step > 1 && prevSig.isNotEmpty() && !messageSentAlready) {
                lastFeedback = if (snap.signature == prevSig && lastFeedback.isBlank()) {
                    "Screen did NOT change after $lastActDesc. Try another element, open_deep_link, or need_vision."
                } else if (lastFeedback.isBlank()) {
                    "Screen updated (${snap.activePackage})."
                } else {
                    lastFeedback
                }
            }
            prevSig = snap.signature
            uiSigs.add(snap.signature)

            val stuck2 = uiSigs.size >= 2 && uiSigs[uiSigs.lastIndex] == uiSigs[uiSigs.lastIndex - 1]
            val checklistStr = formatChecklist(checklist, checklistIdx)
            val scratchStr = formatScratchpadSummary(scratchpad)
            val playbookStr = AppPlaybooks.getPlaybookHint(goal, snap.activePackage)

            // GOAL-DRIFT CRITIC (Self-Correction every 3 steps)
            if (step >= 3 && step % 3 == 0 && !stuck2 && !messageSentAlready && snap.lines.size >= 2) {
                val verdict = AiClient.evaluateGoalDrift(
                    ctx = service,
                    goal = goal,
                    checklistBlock = checklistStr,
                    history = history,
                    uiLines = snap.lines,
                    pkg = snap.activePackage
                ) { st -> service.showHud("[$step] 🔍 Critic...", paused = false) }
                if (verdict != null && !verdict.optBoolean("on_track", true)) {
                    val advice = verdict.optString("advice", "Off-track! Go back and follow playbook.")
                    val sugAct = verdict.optString("suggested_action", "back")
                    ConfigStore.log("[🔍 CRITIC DRIFT] $advice (suggest=$sugAct)")
                    lastFeedback = "CRITIC ALERT: $advice"
                    if (sugAct == "back") {
                        TraceStore.recordStep(step, snap.activePackage, snap.lines, "Critic", "back", advice, changedStatus)
                        service.pressBack()
                        delay(850)
                        continue
                    } else if (sugAct == "open_deep_link" && verdict.optString("target").isNotBlank()) {
                        val tgt = verdict.optString("target")
                        val res = AppPlaybooks.openDeepLink(service, tgt)
                        TraceStore.recordStep(step, snap.activePackage, snap.lines, "Critic", "open_deep_link($tgt)", advice, changedStatus)
                        ConfigStore.log("[CRITIC DEEP_LINK] $tgt -> $res")
                        delay(1500)
                        continue
                    }
                }
            }

            var cmd: JSONObject? = null
            var engine = ""
            var activeSomMarks: Map<Int, Rect> = emptyMap()

            // SMART STUCK RECOVERY (Smart Brain + fixed need_vision handling!)
            if (stuck2 && (step - lastReplanStep >= 4) && snap.lines.size >= 2) {
                lastReplanStep = step
                try {
                    val rec = AiClient.replanWhenStuck(
                        ctx = service,
                        goal = goal,
                        checklistBlock = checklistStr,
                        scratchpad = scratchStr,
                        playbook = playbookStr,
                        history = history,
                        uiLines = snap.lines,
                        pkg = snap.activePackage
                    ) { st -> service.showHud("[$step] $st", paused = false) }
                    val tip = rec.json.optString("recovery_tip", "")
                    if (tip.isNotBlank()) {
                        memory = tip
                        ConfigStore.log("[🧠 RE-PLAN] $tip")
                    }
                    var resolved = rec.json
                    engine = rec.engine
                    if (resolved.optString("action") == "need_vision" && visionAllowed) {
                        val som = SomVision.captureAnnotatedFrame(service, snap)
                        val vReply = if (som != null) {
                            activeSomMarks = som.markRects
                            AiClient.decideSomVisionAction(service, goal, memory, history, som) { st ->
                                service.showHud("[$step] $st", paused = false)
                            }
                        } else null
                        if (vReply != null) {
                            resolved = vReply.json
                            engine = vReply.engine
                        }
                    }
                    cmd = resolved
                    uiSigs.clear()
                } catch (e: Exception) {
                    ConfigStore.log("[RE-PLAN skip] ${e.message}")
                }
            }

            if (cmd == null) {
                if (snap.lines.size >= 2 && !(stuck2 && visionAllowed)) {
                    val reply = AiClient.decideUiStep(
                        ctx = service,
                        goal = goal,
                        checklistBlock = checklistStr,
                        scratchpad = scratchStr,
                        playbook = playbookStr,
                        memory = memory,
                        lastFeedback = lastFeedback,
                        history = history,
                        uiLines = snap.lines,
                        pkg = snap.activePackage,
                        allowVision = visionAllowed
                    ) { st -> service.showHud("[$step] $st", paused = false) }
                    var resolved = reply.json
                    engine = reply.engine

                    if (resolved.optString("action") == "need_vision" && visionAllowed) {
                        val som = SomVision.captureAnnotatedFrame(service, snap)
                        val vReply = if (som != null) {
                            activeSomMarks = som.markRects
                            AiClient.decideSomVisionAction(service, goal, memory, history, som) { st ->
                                service.showHud("[$step] $st", paused = false)
                            }
                        } else null
                        if (vReply != null) {
                            resolved = vReply.json
                            engine = vReply.engine
                        }
                    }
                    cmd = resolved
                } else if (visionAllowed) {
                    val som = SomVision.captureAnnotatedFrame(service, snap)
                    val vReply = if (som != null) {
                        activeSomMarks = som.markRects
                        AiClient.decideSomVisionAction(service, goal, memory, history, som) { st ->
                            service.showHud("[$step] $st", paused = false)
                        }
                    } else null
                    if (vReply != null) {
                        cmd = vReply.json
                        engine = vReply.engine
                        uiSigs.clear()
                    }
                }
            }

            lastFeedback = ""

            if (cmd == null) {
                delay(900)
                continue
            }
            val actionCmd = cmd
            val memUpdate = actionCmd.optString("memory", "")
            if (memUpdate.isNotBlank()) memory = memUpdate

            val saveNote = actionCmd.optString("save_note", "").trim()
            if (saveNote.contains("=")) {
                val k = saveNote.substringBefore("=").trim()
                val v = saveNote.substringAfter("=").trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    scratchpad[k] = v
                    ConfigStore.log("[NOTE] Saved $k = $v")
                }
            }

            if (actionCmd.optBoolean("step_done", false) && checklistIdx < checklist.size - 1) {
                checklistIdx++
                ConfigStore.log("[CHECKLIST] Next -> ${checklist[checklistIdx]}")
            }

            val aiMs = (System.currentTimeMillis() - t0) - uiMs
            val act = actionCmd.optString("action", "?")
            val reason = actionCmd.optString("reason", "")

            // Record X-Ray Step Trace
            TraceStore.recordStep(step, snap.activePackage, snap.lines, engine, act, reason, changedStatus)

            if (messageSentAlready &&
                (act == "send_whatsapp" ||
                    (snap.activePackage in CHAT_PACKAGES &&
                        (act == "tap_and_paste" || act == "tap_and_type" || act == "type" ||
                            (act == "tap_id" && snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true))))
            ) {
                ConfigStore.log("[GUARD] Blocked duplicate chat send -> finishing cleanly!")
                service.showHud("Done! (Sent)", paused = false)
                delay(1500)
                return Pair(true, finalSummary)
            }

            ConfigStore.log("[$step/$maxSteps] $engine (${uiMs}ms UI | ${aiMs}ms AI | Δ=$changedStatus) -> $act: $reason")
            service.showHud("[$step] ${act.uppercase()}: $reason", paused = false)
            HymForegroundService.updateGuard(service, "Step $step: $act — $reason")

            lastActDesc = "$act($reason)"
            history.add(lastActDesc)

            when (act) {
                "ocr_scan" -> {
                    forceOcrNext = true
                    lastFeedback = "Fresh offline OCR scan triggered."
                    continue
                }

                "open_deep_link" -> {
                    val target = actionCmd.optString("target").ifBlank { actionCmd.optString("url") }
                    val res = AppPlaybooks.openDeepLink(service, target)
                    ConfigStore.log("[DEEP_LINK] $target -> $res")
                    lastFeedback = res
                    uiSigs.clear()
                    delay(1500)
                    continue
                }

                "scroll_and_collect" -> {
                    val maxSc = actionCmd.optInt("max_scrolls", 10)
                    val sortAz = actionCmd.optBoolean("sort_az", true)
                    val hint = actionCmd.optString("filter_hint", "list items")
                    val saveKey = actionCmd.optString("save_as", "collected_list").ifBlank { "collected_list" }

                    val collected = ListCollector.scrollAndCollect(
                        service = service,
                        maxScrolls = maxSc,
                        sortAz = sortAz,
                        filterHint = hint
                    ) { st -> service.showHud("[$step] $st", paused = false) }

                    if (collected.items.isNotEmpty()) {
                        scratchpad[saveKey] = collected.formattedText
                        lastFeedback = "Collected ${collected.items.size} clean items into @$saveKey! You can now send @$saveKey via send_whatsapp or copy_text or return done."
                        finalSummary = "✅ ${collected.items.size}টি আইটেম সংগ্রহ করা হয়েছে:\n\n${collected.formattedText.take(1200)}"
                        if (checklistIdx < checklist.size - 1) checklistIdx++
                    } else {
                        lastFeedback = "scroll_and_collect found 0 matching items on this screen. Make sure the actual list is open first."
                    }
                    uiSigs.clear()
                    delay(600)
                    continue
                }

                "send_whatsapp" -> {
                    val contact = actionCmd.optString("contact").trim()
                    val alt = actionCmd.optString("contact_alt").trim()
                    val rawMsg = actionCmd.optString("message").trim()
                    val expandedMsg = expandPlaceholders(rawMsg, scratchpad)

                    val pipeRes = FastPipelines.sendWhatsAppDirect(service, contact, alt, expandedMsg)
                    if (pipeRes.handled && pipeRes.success) {
                        messageSentAlready = true
                        finalSummary = "✅ WhatsApp-এ পাঠানো হয়েছে (${pipeRes.summary})!\n\n${expandedMsg.take(600)}"
                        ConfigStore.log("[TOOL] send_whatsapp SUCCESS -> ${pipeRes.summary}")
                        service.showHud("Sent!", paused = false)
                        delay(1500)
                        return Pair(true, finalSummary)
                    } else {
                        lastFeedback = "send_whatsapp notice: ${pipeRes.summary}. ${pipeRes.fallbackUiGoal}"
                        uiSigs.clear()
                        delay(900)
                        continue
                    }
                }

                "copy_text" -> {
                    val expanded = expandPlaceholders(actionCmd.optString("text"), scratchpad)
                    service.setClipboardSafe(expanded)
                    lastFeedback = "Copied ${expanded.length} chars to clipboard."
                    delay(350)
                    continue
                }
            }

            val clickedSendBtn = act == "tap_id" &&
                snap.activePackage in CHAT_PACKAGES &&
                snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true

            val done = executeUiAction(service, actionCmd, snap, activeSomMarks)
            if (done) {
                ConfigStore.log("=== UI GOAL DONE in $step steps ===")
                service.showHud("Done!", paused = false)
                delay(1500)
                return Pair(true, finalSummary)
            }

            if (clickedSendBtn) {
                delay(700)
                val postRoot = ScreenReader.findTargetRoot(service)
                val cleared = postRoot == null || !FastPipelines.hasWhatsAppTypedText(postRoot)
                if (cleared) {
                    messageSentAlready = true
                    if (autoStopOnSend) {
                        ConfigStore.log("=== MESSAGE SENT & VERIFIED (Auto-Stop in $step steps) ===")
                        service.showHud("Sent!", paused = false)
                        delay(1500)
                        return Pair(true, finalSummary)
                    } else {
                        lastFeedback = "MESSAGE ALREADY SENT! Do NOT type, paste, or tap Send again. Return done now."
                    }
                }
            }

            delay(adaptiveDelayMs(act))
        }
        ConfigStore.log("[STOP] Reached max $maxSteps steps.")
        return Pair(false, "")
    }

    private suspend fun executeUiAction(
        service: HymAccessibilityService,
        cmd: JSONObject,
        snap: ScreenSnapshot,
        somMarks: Map<Int, Rect>
    ): Boolean {
        return when (cmd.optString("action")) {
            "open_app" -> {
                service.openApp(cmd.optString("app"))
                false
            }
            "tap_id" -> {
                val el = snap.elements[cmd.optInt("id", -1)]
                if (el != null) {
                    if (el.kind == "OCR") {
                        service.tapHuman(el.rect)
                    } else {
                        service.clickElementSmart(el)
                    }
                }
                false
            }
            "tap_mark" -> {
                val markId = cmd.optInt("mark", -1)
                val rect = somMarks[markId]
                if (rect != null) {
                    service.tapHuman(rect)
                }
                false
            }
            "tap_and_type" -> {
                val el = snap.elements[cmd.optInt("id", -1)]
                service.inputTextSmart(el, cmd.optString("text"), cmd.optBoolean("submit", false))
                false
            }
            "tap_and_paste" -> {
                val el = snap.elements[cmd.optInt("id", -1)]
                service.pasteIntoField(el)
                false
            }
            "tap" -> {
                service.tapNorm(cmd.optInt("x", 500), cmd.optInt("y", 500))
                false
            }
            "type" -> {
                service.inputTextSmart(null, cmd.optString("text"), cmd.optBoolean("submit", false))
                false
            }
            "scroll_down" -> {
                service.swipeHuman(500, 780, 500, 240)
                false
            }
            "scroll_up" -> {
                service.swipeHuman(500, 260, 500, 780)
                false
            }
            "back" -> {
                service.pressBack()
                false
            }
            "home" -> {
                service.pressHome()
                false
            }
            "wait" -> {
                delay(cmd.optInt("seconds", 2).coerceIn(1, 8) * 1000L)
                false
            }
            "done" -> true
            else -> false
        }
    }

    private fun adaptiveDelayMs(act: String): Long = when (act) {
        "open_app" -> 1500L
        "type", "tap_and_type", "tap_and_paste" -> 600L
        "scroll_down", "scroll_up" -> 750L
        "wait" -> 100L
        else -> 750L
    }
}
