package com.hym.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

object ChatManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val messages = ArrayList<ChatMessage>()
    private var loaded = false

    private var chatListener: ((List<ChatMessage>) -> Unit)? = null
    private var sheetReplyListener: ((reply: String, pendingPlanMsg: ChatMessage?) -> Unit)? = null

    private val SENSITIVE_PIPELINES = setOf("yt_to_whatsapp", "whatsapp_msg", "dial")
    private val SENSITIVE_WORDS = listOf(
        "send", "message", "sms", "post", "comment", "delete", "remove", "call", "dial",
        "pay", "transfer", "buy", "order", "share", "পাঠাও", "মেসেজ", "কল", "পোস্ট", "ডিলিট", "কমেন্ট"
    )
    private val SCREEN_WORDS = listOf(
        "screen", "ei screen", "এই স্ক্রিন", "স্ক্রিনে", "রিপ্লাই", "reply", "summarize",
        "কি লেখা", "কী লেখা", "read screen", "পড়ো", "পড়ো", "এটা কি", "এটা কী"
    )

    @Synchronized
    fun ensureLoaded(ctx: Context): List<ChatMessage> {
        if (!loaded) {
            messages.clear()
            messages.addAll(MemoryStore.loadChat(ctx))
            if (messages.isEmpty()) {
                messages.add(
                    ChatMessage(
                        id = System.currentTimeMillis(),
                        isUser = false,
                        text = "হাই! আমি HYM AI v3.0 ✦\nযেকোনো কথা বলো বা কাজ দাও—সেনসিটিভ কাজ হলে আমি আগে সুন্দর করে প্ল্যান সাজিয়ে তোমার পারমিশন নেবো, তারপর কাজ করবো।"
                    )
                )
            }
            loaded = true
        }
        return messages.toList()
    }

    fun setChatListener(ctx: Context, listener: ((List<ChatMessage>) -> Unit)?) {
        chatListener = listener
        if (listener != null) {
            val snap = ensureLoaded(ctx)
            mainHandler.post { listener.invoke(snap) }
        }
    }

    fun setSheetListener(listener: ((String, ChatMessage?) -> Unit)?) {
        sheetReplyListener = listener
    }

    @Synchronized
    private fun pushAndNotify(ctx: Context, msg: ChatMessage) {
        ensureLoaded(ctx)
        messages.add(msg)
        while (messages.size > 40) messages.removeAt(0)
        MemoryStore.saveChat(ctx, messages)
        val snap = messages.toList()
        mainHandler.post { chatListener?.invoke(snap) }
    }

    @Synchronized
    fun updatePlanState(ctx: Context, msgId: Long, newState: String) {
        ensureLoaded(ctx)
        val idx = messages.indexOfFirst { it.id == msgId }
        if (idx != -1) {
            messages[idx] = messages[idx].copy(planState = newState)
            MemoryStore.saveChat(ctx, messages)
            val snap = messages.toList()
            mainHandler.post { chatListener?.invoke(snap) }
        }
    }

    @Synchronized
    fun clearAll(ctx: Context) {
        messages.clear()
        MemoryStore.clearChat(ctx)
        loaded = false
        val fresh = ensureLoaded(ctx)
        mainHandler.post { chatListener?.invoke(fresh) }
    }

    fun postSystemReport(ctx: Context, text: String) {
        pushAndNotify(
            ctx,
            ChatMessage(
                id = System.currentTimeMillis(),
                isUser = false,
                text = text,
                meta = "✦ HYM REPORT"
            )
        )
        mainHandler.post { sheetReplyListener?.invoke(text, null) }
    }

    fun sendUserMessage(
        ctx: Context,
        rawText: String,
        fromOverlay: Boolean,
        onRequireBackground: () -> Unit = {}
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        ensureLoaded(ctx)
        pushAndNotify(ctx, ChatMessage(id = System.currentTimeMillis(), isUser = true, text = text))

        if (!ConfigStore.hasAnyKey(ctx)) {
            val warn = "আগে ⚙ Settings-এ গিয়ে অন্তত ১টা ফ্রি API Key সেভ করো।"
            postSystemReport(ctx, warn)
            return
        }

        val thinkingId = System.currentTimeMillis() + 1
        pushAndNotify(ctx, ChatMessage(id = thinkingId, isUser = false, text = "ভাবছি..."))
        if (fromOverlay) {
            mainHandler.post { sheetReplyListener?.invoke("ভাবছি...", null) }
        }

        scope.launch {
            try {
                val recentBlock = buildRecentChatContext()
                val facts = MemoryStore.formatFactsForPrompt(ctx)
                val needsScreen = fromOverlay || SCREEN_WORDS.any { text.lowercase().contains(it) }
                val screenCtx = if (needsScreen) {
                    ScreenContextStore.captureLiveNow(HymAccessibilityService.instance)
                } else {
                    ""
                }

                if (screenCtx.startsWith("PRIVACY_SHIELD:")) {
                    replaceThinking(ctx, thinkingId, "🛡️ Privacy Shield চালু আছে ($screenCtx)। পাসওয়ার্ড বা ব্যাংকিং স্ক্রিন পড়া নিরাপদ নয়।", null)
                    return@launch
                }

                val aiReply = AiClient.chatAndPlan(
                    ctx = ctx,
                    userText = text,
                    recentChat = recentBlock,
                    savedMemory = facts,
                    screenContext = screenCtx
                ) { st ->
                    if (fromOverlay) {
                        mainHandler.post { sheetReplyListener?.invoke(st, null) }
                    }
                }

                val json = aiReply.json
                val mode = json.optString("mode", "chat").lowercase()
                val replyText = json.optString("reply").ifBlank { "ঠিক আছে!" }

                when (mode) {
                    "memory_save" -> {
                        val mk = json.optString("memory_key").trim()
                        val mv = json.optString("memory_value").trim()
                        if (mk.isNotEmpty() && mv.isNotEmpty()) {
                            MemoryStore.saveFact(ctx, mk, mv)
                            ConfigStore.log("[MEMORY] Saved $mk = $mv")
                        }
                        replaceThinking(ctx, thinkingId, "🧠 $replyText", null)
                    }

                    "plan" -> {
                        val pipeline = json.optString("pipeline", "ui_agent").lowercase()
                        val summary = json.optString("plan_summary").ifBlank {
                            "Action: $pipeline (${json.optString("query").ifBlank { json.optString("clean_goal", text) }})"
                        }

                        // HARD-CODED PERMISSION TIER LOCK (Never relies solely on AI!)
                        val hardSensitive = pipeline in SENSITIVE_PIPELINES ||
                            json.optBoolean("sensitive", false) ||
                            SENSITIVE_WORDS.any { text.lowercase().contains(it) }
                        val mustAsk = hardSensitive || ConfigStore.isAlwaysAsk(ctx)

                        if (mustAsk) {
                            val planMsg = ChatMessage(
                                id = thinkingId,
                                isUser = false,
                                text = replyText,
                                meta = "✦ ${aiReply.engine}",
                                planSteps = summary,
                                planRouteJson = json.toString(),
                                planState = "pending",
                                isSensitive = hardSensitive
                            )
                            replaceMessageExact(ctx, thinkingId, planMsg)
                            mainHandler.post {
                                sheetReplyListener?.invoke("$replyText\n\n$summary", planMsg)
                            }
                        } else {
                            // Safe action -> Execute immediately!
                            val svc = HymAccessibilityService.instance
                            if (svc == null) {
                                val planMsg = ChatMessage(
                                    id = thinkingId,
                                    isUser = false,
                                    text = "$replyText\n(আগে Accessibility থেকে HYM AI Engine অন করো)",
                                    meta = "✦ ${aiReply.engine}",
                                    planSteps = summary,
                                    planRouteJson = json.toString(),
                                    planState = "pending",
                                    isSensitive = false
                                )
                                replaceMessageExact(ctx, thinkingId, planMsg)
                            } else {
                                val runMsg = ChatMessage(
                                    id = thinkingId,
                                    isUser = false,
                                    text = replyText,
                                    meta = "✦ ${aiReply.engine}",
                                    planSteps = summary,
                                    planRouteJson = json.toString(),
                                    planState = "approved",
                                    isSensitive = false
                                )
                                replaceMessageExact(ctx, thinkingId, runMsg)
                                mainHandler.post {
                                    sheetReplyListener?.invoke("⚡ $replyText", null)
                                    onRequireBackground()
                                }
                                AgentEngine.executePreparedRoute(svc, json, text, thinkingId)
                            }
                        }
                    }

                    else -> {
                        replaceThinking(ctx, thinkingId, replyText, "✦ ${aiReply.engine}")
                    }
                }
            } catch (e: Exception) {
                replaceThinking(ctx, thinkingId, "⚠️ এরর: ${e.message?.take(120)}", "✦ ERROR")
            }
        }
    }

    fun approvePlan(ctx: Context, msg: ChatMessage, onBackground: () -> Unit = {}) {
        val svc = HymAccessibilityService.instance
        if (svc == null) {
            postSystemReport(ctx, "⚠️ আগে Accessibility Settings থেকে 'HYM AI Engine' চালু করো।")
            return
        }
        try {
            val route = JSONObject(msg.planRouteJson)
            updatePlanState(ctx, msg.id, "approved")
            onBackground()
            AgentEngine.executePreparedRoute(svc, route, msg.planSteps.ifBlank { msg.text }, msg.id)
        } catch (e: Exception) {
            updatePlanState(ctx, msg.id, "failed")
            postSystemReport(ctx, "⚠️ প্ল্যান চালু করা যায়নি: ${e.message}")
        }
    }

    fun cancelPlan(ctx: Context, msg: ChatMessage) {
        updatePlanState(ctx, msg.id, "cancelled")
        mainHandler.post { sheetReplyListener?.invoke("কাজটা বাতিল করা হয়েছে। চাইলে বদলে আবার বলো।", null) }
    }

    @Synchronized
    private fun buildRecentChatContext(): String {
        return messages.takeLast(6).joinToString("\n") { m ->
            val who = if (m.isUser) "User" else "AI"
            val extra = if (m.planSteps.isNotBlank()) " [Plan(${m.planState}): ${m.planSteps.replace("\n", "; ")}]" else ""
            "$who: ${m.text.take(180)}$extra"
        }
    }

    @Synchronized
    private fun replaceThinking(ctx: Context, id: Long, newText: String, meta: String?) {
        val idx = messages.indexOfFirst { it.id == id }
        val updated = ChatMessage(
            id = id,
            isUser = false,
            text = newText,
            meta = meta ?: "✦ HYM AI"
        )
        if (idx != -1) messages[idx] = updated else messages.add(updated)
        MemoryStore.saveChat(ctx, messages)
        val snap = messages.toList()
        mainHandler.post {
            chatListener?.invoke(snap)
            sheetReplyListener?.invoke(newText, null)
        }
    }

    @Synchronized
    private fun replaceMessageExact(ctx: Context, id: Long, msg: ChatMessage) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx != -1) messages[idx] = msg else messages.add(msg)
        MemoryStore.saveChat(ctx, messages)
        val snap = messages.toList()
        mainHandler.post { chatListener?.invoke(snap) }
    }
}
