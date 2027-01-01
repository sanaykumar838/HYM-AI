package com.hym.ai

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
        HymForegroundService.startGuard(service, "Running: ${rawGoal.take(36)}")

        currentJob = scope.launch {
            try {
                val tStart = System.currentTimeMillis()
                val pipeName = route.optString("pipeline", "ui_agent").lowercase()
                ConfigStore.log("=== EXEC (v3.0) [$pipeName]: $rawGoal ===")
                service.showHud("Starting $pipeName...", paused = false)
                delay(250)

                var uiGoal = route.optString("clean_goal").ifBlank { rawGoal }
                var autoStopOnSend = false

                if (pipeName != "ui_agent") {
                    val res = FastPipelines.run(service, route, rawGoal)
                    if (res.handled) {
                        val totalSec = (System.currentTimeMillis() - tStart) / 1000.0
                        val badge = if (res.success) "Done!" else "Notice: ${res.summary.take(26)}"
                        ConfigStore.log("=== FINISHED (${"%.1f".format(totalSec)}s): ${res.summary} ===")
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

                val uiSuccess = runFastUiLoop(service, uiGoal, autoStopOnSend)
                if (chatMsgId != -1L) {
                    ChatManager.updatePlanState(service, chatMsgId, if (uiSuccess) "done" else "failed")
                }
                if (uiSuccess) {
                    ChatManager.postSystemReport(service, "✅ টাস্ক সম্পন্ন হয়েছে!")
                }
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (_: CancellationException) {
                ConfigStore.log("[STOPPED] Cancelled by user.")
                if (chatMsgId != -1L) ChatManager.updatePlanState(service, chatMsgId, "cancelled")
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (e: Exception) {
                ConfigStore.log("[ERROR] ${e.message}")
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

    private suspend fun runFastUiLoop(
        service: HymAccessibilityService,
        goal: String,
        autoStopOnSend: Boolean
    ): Boolean {
        val maxSteps = ConfigStore.getMaxSteps(service)
        val visionAllowed = ConfigStore.isVisionEnabled(service)
        val history = ArrayList<String>()
        val uiSigs = ArrayList<String>()
        var memory = ""
        var lastFeedback = ""
        var prevSig = ""
        var lastActDesc = ""
        var messageSentAlready = false

        for (step in 1..maxSteps) {
            if (!isRunning) return false
            waitIfPaused()
            if (!isRunning) return false

            // On Resume after manual user interaction, flush stale screen context so AI reads fresh state!
            if (resumedFreshFlag) {
                resumedFreshFlag = false
                uiSigs.clear()
                prevSig = ""
                lastFeedback = "User manually resumed here. Inspect the fresh screen carefully before acting."
            }

            val t0 = System.currentTimeMillis()
            val snap = ScreenReader.captureUi(service, maxElements = 42)
            val uiMs = System.currentTimeMillis() - t0

            // HARD PRIVACY SHIELD AUTO-PAUSE
            if (snap.privacyReason != null) {
                pause(service, "🛡️ ${snap.privacyReason} — tap RESUME after leaving")
                waitIfPaused()
                continue
            }

            if (step > 1 && prevSig.isNotEmpty() && !messageSentAlready) {
                lastFeedback = if (snap.signature == prevSig) {
                    "Screen did NOT change after $lastActDesc. Try another element/scroll or need_vision."
                } else {
                    "Screen updated (${snap.activePackage})."
                }
            }
            prevSig = snap.signature
            uiSigs.add(snap.signature)

            val stuck2 = uiSigs.size >= 2 && uiSigs[uiSigs.lastIndex] == uiSigs[uiSigs.lastIndex - 1]
            var cmd: JSONObject? = null
            var engine = ""
            var activeSomMarks: Map<Int, Rect> = emptyMap()

            if (snap.lines.size >= 3 && !(stuck2 && visionAllowed)) {
                val reply = AiClient.decideUiStep(
                    ctx = service,
                    goal = goal,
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
                // Sparse UI (FB Lite / Instagram / Canvas) -> Auto Set-of-Mark Vision!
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

            if (cmd == null) {
                delay(900)
                continue
            }
            val actionCmd = cmd
            val memUpdate = actionCmd.optString("memory", "")
            if (memUpdate.isNotBlank()) memory = memUpdate

            val aiMs = (System.currentTimeMillis() - t0) - uiMs
            val act = actionCmd.optString("action", "?")
            val reason = actionCmd.optString("reason", "")

            // HARD ANTI-REPEAT GUARD in chat apps
            if (messageSentAlready &&
                snap.activePackage in CHAT_PACKAGES &&
                (act == "tap_and_paste" || act == "tap_and_type" || act == "type" ||
                    (act == "tap_id" && snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true))
            ) {
                ConfigStore.log("[GUARD] Blocked duplicate chat send -> finishing cleanly!")
                service.showHud("Done! (Sent)", paused = false)
                delay(1500)
                return true
            }

            ConfigStore.log("[$step/$maxSteps] $engine (${uiMs}ms UI | ${aiMs}ms AI) -> $act: $reason")
            service.showHud("[$step] ${act.uppercase()}: $reason", paused = false)
            HymForegroundService.updateGuard(service, "Step $step: $act — $reason")

            lastActDesc = "$act($reason)"
            history.add(lastActDesc)

            val clickedSendBtn = act == "tap_id" &&
                snap.activePackage in CHAT_PACKAGES &&
                snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true

            val done = executeUiAction(service, actionCmd, snap, activeSomMarks)
            if (done) {
                ConfigStore.log("=== UI GOAL DONE in $step steps ===")
                service.showHud("Done!", paused = false)
                delay(1500)
                return true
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
                        return true
                    } else {
                        lastFeedback = "MESSAGE ALREADY SENT! Do NOT type, paste, or tap Send again. Return done now."
                    }
                }
            }

            delay(adaptiveDelayMs(act))
        }
        ConfigStore.log("[STOP] Reached max $maxSteps steps.")
        return false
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
                if (el != null) service.clickElementSmart(el)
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
