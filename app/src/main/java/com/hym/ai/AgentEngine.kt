package com.hym.ai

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

    private val CHAT_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "com.facebook.orca"
    )

    val isRunning: Boolean
        get() = currentJob?.isActive == true

    fun startGoal(service: HymAccessibilityService, goal: String) {
        stop(service)
        HymForegroundService.startGuard(service, "Routing: ${goal.take(36)}")
        currentJob = scope.launch {
            try {
                val tStart = System.currentTimeMillis()
                ConfigStore.log("=== GOAL (v2.2): $goal ===")
                service.showHud("Routing command...")
                delay(200)

                val routeReply = AiClient.routeGoal(service, goal) { st ->
                    service.showHud(st)
                }
                val routeMs = System.currentTimeMillis() - tStart
                val pipeName = routeReply.json.optString("pipeline", "ui_agent")
                ConfigStore.log("Route (${routeReply.engine}, ${routeMs}ms) -> $pipeName")

                var uiGoal = routeReply.json.optString("clean_goal").ifBlank { goal }
                var autoStopOnSend = false

                if (pipeName != "ui_agent") {
                    val res = FastPipelines.run(service, routeReply.json, goal)
                    if (res.handled) {
                        val totalSec = (System.currentTimeMillis() - tStart) / 1000.0
                        val badge = if (res.success) "Done!" else "Notice: ${res.summary.take(28)}"
                        ConfigStore.log("=== FINISHED (${"%.1f".format(totalSec)}s): ${res.summary} ===")
                        service.showHud(badge)
                        delay(2000)
                        service.hideHud()
                        HymForegroundService.stopGuard(service)
                        return@launch
                    } else if (res.fallbackUiGoal.isNotBlank()) {
                        uiGoal = res.fallbackUiGoal
                        autoStopOnSend = res.autoStopOnSend
                    }
                }

                runFastUiLoop(service, uiGoal, autoStopOnSend)
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (_: CancellationException) {
                ConfigStore.log("[STOPPED] Cancelled by user.")
                service.hideHud()
                HymForegroundService.stopGuard(service)
            } catch (e: Exception) {
                ConfigStore.log("[ERROR] ${e.message}")
                service.showHud("Err: ${e.message?.take(34)}")
                delay(2800)
                service.hideHud()
                HymForegroundService.stopGuard(service)
            }
        }
    }

    fun stop(service: HymAccessibilityService?) {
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

    private suspend fun runFastUiLoop(
        service: HymAccessibilityService,
        goal: String,
        autoStopOnSend: Boolean
    ) {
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
            if (!isRunning) return
            val t0 = System.currentTimeMillis()
            val snap = ScreenReader.captureUi(service, maxElements = 42)
            val uiMs = System.currentTimeMillis() - t0

            if (step > 1 && prevSig.isNotEmpty() && !messageSentAlready) {
                lastFeedback = if (snap.signature == prevSig) {
                    "Screen did NOT change after $lastActDesc. Try another element/scroll."
                } else {
                    "Screen updated (${snap.activePackage})."
                }
            }
            prevSig = snap.signature
            uiSigs.add(snap.signature)

            val stuck3 = uiSigs.size >= 3 &&
                uiSigs[uiSigs.lastIndex] == uiSigs[uiSigs.lastIndex - 1] &&
                uiSigs[uiSigs.lastIndex] == uiSigs[uiSigs.lastIndex - 2]

            var cmd: JSONObject? = null
            var engine = ""

            if (snap.lines.size >= 2 && !(stuck3 && visionAllowed)) {
                val reply = AiClient.decideUiStep(
                    ctx = service,
                    goal = goal,
                    memory = memory,
                    lastFeedback = lastFeedback,
                    history = history,
                    uiLines = snap.lines,
                    pkg = snap.activePackage,
                    allowVision = visionAllowed
                ) { st -> service.showHud("[$step] $st") }
                var resolved = reply.json
                engine = reply.engine

                if (resolved.optString("action") == "need_vision" && visionAllowed) {
                    val b64 = ScreenReader.captureScreenshotJpegBase64(service)
                    val vReply = if (b64 != null) {
                        AiClient.decideVisionAction(service, goal, memory, history, b64) { st ->
                            service.showHud("[$step] $st")
                        }
                    } else null
                    if (vReply != null) {
                        resolved = vReply.json
                        engine = vReply.engine
                    }
                }
                cmd = resolved
            } else if (visionAllowed) {
                val b64 = ScreenReader.captureScreenshotJpegBase64(service)
                val vReply = if (b64 != null) {
                    AiClient.decideVisionAction(service, goal, memory, history, b64) { st ->
                        service.showHud("[$step] $st")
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

            if (messageSentAlready &&
                snap.activePackage in CHAT_PACKAGES &&
                (act == "tap_and_paste" || act == "tap_and_type" || act == "type" ||
                    (act == "tap_id" && snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true))
            ) {
                ConfigStore.log("[GUARD] Blocked duplicate chat send -> finishing cleanly!")
                service.showHud("Done! (Sent)")
                delay(1600)
                return
            }

            ConfigStore.log("[$step/$maxSteps] $engine (${uiMs}ms UI | ${aiMs}ms AI) -> $act: $reason")
            service.showHud("[$step] ${act.uppercase()}: $reason")
            HymForegroundService.updateGuard(service, "Step $step: $act — $reason")

            lastActDesc = "$act($reason)"
            history.add(lastActDesc)

            val clickedSendBtn = act == "tap_id" &&
                snap.activePackage in CHAT_PACKAGES &&
                snap.elements[actionCmd.optInt("id", -1)]?.let { isSendButton(it) } == true

            val done = executeUiAction(service, actionCmd, snap)
            if (done) {
                ConfigStore.log("=== UI GOAL DONE in $step steps ===")
                service.showHud("Done!")
                delay(1800)
                return
            }

            if (clickedSendBtn) {
                delay(700)
                val postRoot = ScreenReader.findTargetRoot(service)
                val cleared = postRoot == null || !FastPipelines.hasWhatsAppTypedText(postRoot)
                if (cleared) {
                    messageSentAlready = true
                    if (autoStopOnSend) {
                        ConfigStore.log("=== MESSAGE SENT & VERIFIED (Auto-Stop in $step steps) ===")
                        service.showHud("Sent!")
                        delay(1800)
                        return
                    } else {
                        lastFeedback = "MESSAGE ALREADY SENT! Do NOT type, paste, or tap Send again. Return done now."
                    }
                }
            }

            delay(adaptiveDelayMs(act))
        }
        ConfigStore.log("[STOP] Reached max $maxSteps steps.")
    }

    private suspend fun executeUiAction(
        service: HymAccessibilityService,
        cmd: JSONObject,
        snap: ScreenSnapshot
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
