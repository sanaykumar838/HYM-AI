package com.hym.ai

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

object ChatManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessions = ArrayList<ChatSession>()
    private var activeSessionId: String = ""
    private var loaded = false

    @Volatile
    private var activeChatJob: Job? = null

    @Volatile
    private var activeThinkingId: Long = -1L

    private var chatListener: ((List<ChatMessage>) -> Unit)? = null
    private var sessionsListener: ((List<ChatSession>, String) -> Unit)? = null
    private var generatingListener: ((Boolean) -> Unit)? = null
    private var sheetReplyListener: ((reply: String, pendingPlanMsg: ChatMessage?) -> Unit)? = null

    private val SENSITIVE_PIPELINES = setOf("yt_to_whatsapp", "whatsapp_msg", "dial", "fb_group_campaign")
    private val SENSITIVE_WORDS = listOf(
        "send", "message", "sms", "post", "comment", "delete", "remove", "call", "dial",
        "pay", "transfer", "buy", "order", "share", "পাঠাও", "মেসেজ", "কল", "পোস্ট", "ডিলিট", "কমেন্ট"
    )
    private val SCREEN_WORDS = listOf(
        "screen", "ei screen", "এই স্ক্রিন", "স্ক্রিনে", "রিপ্লাই", "reply", "summarize",
        "কি লেখা", "কী লেখা", "read screen", "পড়ো", "পড়ো", "এটা কি", "এটা কী"
    )

    val isGenerating: Boolean
        get() = activeChatJob?.isActive == true

    private fun welcomeMessage(): ChatMessage = ChatMessage(
        id = System.currentTimeMillis(),
        isUser = false,
        text = "হাই! আমি HYM AI v4.0 ✦\nএখন Built-in FB Browser (🌐 FB), ৬০–৭০ গ্রুপ Vault, আর X-Ray Debugger যুক্ত আছে। চ্যাটে যেকোনো প্রশ্ন বা গ্রুপ পোস্টের কমান্ড দাও!"
    )

    @Synchronized
    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        sessions.clear()
        sessions.addAll(MemoryStore.loadSessions(ctx))
        if (sessions.isEmpty()) {
            val fresh = ChatSession(
                id = "s_${System.currentTimeMillis()}",
                title = "New Chat",
                updatedAt = System.currentTimeMillis(),
                messages = mutableListOf(welcomeMessage())
            )
            sessions.add(fresh)
            activeSessionId = fresh.id
            MemoryStore.setActiveSessionId(ctx, activeSessionId)
            MemoryStore.saveSessions(ctx, sessions)
        } else {
            val savedId = MemoryStore.getActiveSessionId(ctx)
            activeSessionId = if (sessions.any { it.id == savedId }) savedId else sessions.first().id
        }
        loaded = true
    }

    @Synchronized
    private fun currentSession(ctx: Context): ChatSession {
        ensureLoaded(ctx)
        return sessions.firstOrNull { it.id == activeSessionId } ?: sessions.first().also {
            activeSessionId = it.id
        }
    }

    @Synchronized
    fun getActiveTitle(ctx: Context): String = currentSession(ctx).title

    fun setListeners(
        ctx: Context,
        onMessages: ((List<ChatMessage>) -> Unit)?,
        onSessions: ((List<ChatSession>, String) -> Unit)?,
        onGenerating: ((Boolean) -> Unit)?
    ) {
        chatListener = onMessages
        sessionsListener = onSessions
        generatingListener = onGenerating
        if (onMessages != null || onSessions != null) {
            synchronized(this) {
                ensureLoaded(ctx)
                val msgs = currentSession(ctx).messages.toList()
                val sessList = sessions.sortedByDescending { it.updatedAt }
                val actId = activeSessionId
                val gen = isGenerating
                mainHandler.post {
                    onMessages?.invoke(msgs)
                    onSessions?.invoke(sessList, actId)
                    onGenerating?.invoke(gen)
                }
            }
        }
    }

    fun setSheetListener(listener: ((String, ChatMessage?) -> Unit)?) {
        sheetReplyListener = listener
    }

    @Synchronized
    private fun persistAndNotify(ctx: Context) {
        val cur = currentSession(ctx)
        val msgs = cur.messages.toList()
        val sessList = sessions.sortedByDescending { it.updatedAt }
        val actId = activeSessionId
        MemoryStore.saveSessions(ctx, sessions)
        mainHandler.post {
            chatListener?.invoke(msgs)
            sessionsListener?.invoke(sessList, actId)
        }
    }

    private fun notifyGenerating(state: Boolean) {
        mainHandler.post { generatingListener?.invoke(state) }
    }

    @Synchronized
    fun createNewChat(ctx: Context): ChatSession {
        ensureLoaded(ctx)
        stopGeneration(ctx, silent = true)
        val fresh = ChatSession(
            id = "s_${System.currentTimeMillis()}",
            title = "New Chat",
            updatedAt = System.currentTimeMillis(),
            messages = mutableListOf(welcomeMessage())
        )
        sessions.add(0, fresh)
        activeSessionId = fresh.id
        MemoryStore.setActiveSessionId(ctx, activeSessionId)
        persistAndNotify(ctx)
        return fresh
    }

    @Synchronized
    fun switchSession(ctx: Context, sessionId: String) {
        ensureLoaded(ctx)
        if (sessions.none { it.id == sessionId }) return
        stopGeneration(ctx, silent = true)
        activeSessionId = sessionId
        MemoryStore.setActiveSessionId(ctx, activeSessionId)
        persistAndNotify(ctx)
    }

    @Synchronized
    fun renameSession(ctx: Context, sessionId: String, newTitle: String) {
        ensureLoaded(ctx)
        val clean = newTitle.trim().take(42)
        if (clean.isEmpty()) return
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx != -1) {
            sessions[idx] = sessions[idx].copy(title = clean)
            persistAndNotify(ctx)
        }
    }

    @Synchronized
    fun deleteSession(ctx: Context, sessionId: String) {
        ensureLoaded(ctx)
        val target = sessions.firstOrNull { it.id == sessionId } ?: return
        if (sessionId == activeSessionId) stopGeneration(ctx, silent = true)
        val imgs = target.messages.map { it.imagePath }.filter { it.isNotBlank() }
        MemoryStore.deleteImageFiles(imgs)
        sessions.removeAll { it.id == sessionId }

        if (sessions.isEmpty()) {
            val fresh = ChatSession(
                id = "s_${System.currentTimeMillis()}",
                title = "New Chat",
                updatedAt = System.currentTimeMillis(),
                messages = mutableListOf(welcomeMessage())
            )
            sessions.add(fresh)
            activeSessionId = fresh.id
        } else if (sessionId == activeSessionId) {
            activeSessionId = sessions.maxByOrNull { it.updatedAt }?.id ?: sessions.first().id
        }
        MemoryStore.setActiveSessionId(ctx, activeSessionId)
        persistAndNotify(ctx)
    }

    @Synchronized
    fun clearAll(ctx: Context) {
        ensureLoaded(ctx)
        stopGeneration(ctx, silent = true)
        val cur = currentSession(ctx)
        val imgs = cur.messages.map { it.imagePath }.filter { it.isNotBlank() }
        MemoryStore.deleteImageFiles(imgs)
        cur.messages.clear()
        cur.messages.add(welcomeMessage())
        val idx = sessions.indexOfFirst { it.id == cur.id }
        if (idx != -1) {
            sessions[idx] = cur.copy(title = "New Chat", updatedAt = System.currentTimeMillis())
        }
        persistAndNotify(ctx)
    }

    fun stopGeneration(ctx: Context, silent: Boolean = false) {
        val job = activeChatJob
        activeChatJob = null
        job?.cancel()
        notifyGenerating(false)
        val tid = activeThinkingId
        activeThinkingId = -1L
        if (!silent && tid != -1L) {
            replaceThinking(ctx, tid, "⏹ জেনারেশন থামানো হয়েছে।", "✦ STOPPED")
        }
    }

    @Synchronized
    fun updatePlanState(ctx: Context, msgId: Long, newState: String) {
        ensureLoaded(ctx)
        for (s in sessions) {
            val idx = s.messages.indexOfFirst { it.id == msgId }
            if (idx != -1) {
                s.messages[idx] = s.messages[idx].copy(planState = newState)
                persistAndNotify(ctx)
                return
            }
        }
    }

    fun postSystemReport(ctx: Context, text: String) {
        synchronized(this) {
            val cur = currentSession(ctx)
            cur.messages.add(
                ChatMessage(
                    id = System.currentTimeMillis(),
                    isUser = false,
                    text = text,
                    meta = "✦ HYM REPORT"
                )
            )
            trimSession(cur)
            persistAndNotify(ctx)
        }
        mainHandler.post { sheetReplyListener?.invoke(text, null) }
    }

    fun editAndResend(
        ctx: Context,
        userMsg: ChatMessage,
        newText: String,
        onRequireBackground: () -> Unit = {}
    ) {
        val clean = newText.trim()
        if (clean.isEmpty()) return
        stopGeneration(ctx, silent = true)
        synchronized(this) {
            val cur = currentSession(ctx)
            val idx = cur.messages.indexOfFirst { it.id == userMsg.id }
            if (idx == -1) return
            while (cur.messages.size > idx) {
                cur.messages.removeAt(cur.messages.lastIndex)
            }
            persistAndNotify(ctx)
        }
        sendUserMessage(ctx, clean, fromOverlay = false, imagePath = userMsg.imagePath, onRequireBackground = onRequireBackground)
    }

    fun regenerateReply(
        ctx: Context,
        aiMsg: ChatMessage,
        onRequireBackground: () -> Unit = {}
    ) {
        stopGeneration(ctx, silent = true)
        var targetUser: ChatMessage? = null
        synchronized(this) {
            val cur = currentSession(ctx)
            val aiIdx = cur.messages.indexOfFirst { it.id == aiMsg.id }
            if (aiIdx <= 0) return
            for (i in (aiIdx - 1) downTo 0) {
                if (cur.messages[i].isUser) {
                    targetUser = cur.messages[i]
                    break
                }
            }
            if (targetUser == null) return
            while (cur.messages.size > aiIdx) {
                cur.messages.removeAt(cur.messages.lastIndex)
            }
            persistAndNotify(ctx)
        }
        val u = targetUser ?: return
        runAiForCurrentSession(ctx, u.text, u.imagePath, fromOverlay = false, onRequireBackground = onRequireBackground)
    }

    fun sendUserMessage(
        ctx: Context,
        rawText: String,
        fromOverlay: Boolean,
        imagePath: String = "",
        onRequireBackground: () -> Unit = {}
    ) {
        val text = rawText.trim().ifBlank { if (imagePath.isNotBlank()) "এই ছবিটি বিশ্লেষণ করে বলো।" else "" }
        if (text.isEmpty()) return

        stopGeneration(ctx, silent = true)

        synchronized(this) {
            val cur = currentSession(ctx)
            val isFirstRealMsg = cur.title == "New Chat" && cur.messages.none { it.isUser }
            cur.messages.add(
                ChatMessage(
                    id = System.currentTimeMillis(),
                    isUser = true,
                    text = text,
                    imagePath = imagePath
                )
            )
            trimSession(cur)
            val idx = sessions.indexOfFirst { it.id == cur.id }
            if (idx != -1) {
                val updatedTitle = if (isFirstRealMsg) text.replace("\n", " ").take(34) else cur.title
                sessions[idx] = cur.copy(title = updatedTitle, updatedAt = System.currentTimeMillis())
            }
            persistAndNotify(ctx)
        }

        if (!ConfigStore.hasAnyKey(ctx)) {
            postSystemReport(ctx, "আগে ⚙ Settings-এ গিয়ে অন্তত ১টা ফ্রি API Key সেভ করো।")
            return
        }

        runAiForCurrentSession(ctx, text, imagePath, fromOverlay, onRequireBackground)
    }

    private fun runAiForCurrentSession(
        ctx: Context,
        text: String,
        imagePath: String,
        fromOverlay: Boolean,
        onRequireBackground: () -> Unit
    ) {
        val targetSessionId: String
        val thinkingId = System.currentTimeMillis() + 1
        synchronized(this) {
            val cur = currentSession(ctx)
            targetSessionId = cur.id
            cur.messages.add(ChatMessage(id = thinkingId, isUser = false, text = "ভাবছি..."))
            persistAndNotify(ctx)
        }
        activeThinkingId = thinkingId
        notifyGenerating(true)
        if (fromOverlay) {
            mainHandler.post { sheetReplyListener?.invoke("ভাবছি...", null) }
        }

        activeChatJob = scope.launch {
            try {
                val recentBlock = buildRecentChatContext(ctx, targetSessionId)
                val facts = MemoryStore.formatFactsForPrompt(ctx)
                val needsScreen = imagePath.isBlank() && (fromOverlay || SCREEN_WORDS.any { text.lowercase().contains(it) })
                val screenCtx = if (needsScreen) {
                    ScreenContextStore.captureLiveNow(HymAccessibilityService.instance)
                } else {
                    ""
                }

                if (screenCtx.startsWith("PRIVACY_SHIELD:")) {
                    replaceThinking(ctx, thinkingId, "🛡️ Privacy Shield চালু আছে ($screenCtx)। পাসওয়ার্ড বা ব্যাংকিং স্ক্রিন পড়া নিরাপদ নয়।", "✦ SHIELD")
                    return@launch
                }

                val imgB64 = if (imagePath.isNotBlank()) ChatImageHelper.encodeFileToBase64(imagePath) else null

                val aiReply = AiClient.chatAndPlan(
                    ctx = ctx,
                    userText = text,
                    recentChat = recentBlock,
                    savedMemory = facts,
                    screenContext = screenCtx,
                    imageJpegB64 = imgB64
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
                        replaceThinking(ctx, thinkingId, "🧠 $replyText", "✦ ${aiReply.engine}")
                    }

                    "plan" -> {
                        val pipeline = json.optString("pipeline", "ui_agent").lowercase()
                        val summary = json.optString("plan_summary").ifBlank {
                            "Action: $pipeline (${json.optString("query").ifBlank { json.optString("clean_goal", text) }})"
                        }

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
                                val cleanGoal = json.optString("clean_goal").ifBlank { text }
                                AgentEngine.executePreparedRoute(svc, json, cleanGoal, thinkingId)
                            }
                        }
                    }

                    else -> {
                        replaceThinking(ctx, thinkingId, replyText, "✦ ${aiReply.engine}")
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                replaceThinking(ctx, thinkingId, "⚠️ এরর: ${e.message?.take(120)}", "✦ ERROR")
            } finally {
                if (activeThinkingId == thinkingId) {
                    activeThinkingId = -1L
                    notifyGenerating(false)
                }
            }
        }
    }

    fun approvePlan(ctx: Context, msg: ChatMessage, onBackground: () -> Unit = {}) {
        try {
            val route = JSONObject(msg.planRouteJson)
            val pipe = route.optString("pipeline", "ui_agent").lowercase()

            // Built-in FB Browser campaign does NOT even require Accessibility to be on!
            if (pipe == "fb_group_campaign") {
                updatePlanState(ctx, msg.id, "approved")
                val postPrompt = route.optString("post_prompt").ifBlank {
                    route.optString("message").ifBlank { route.optString("clean_goal", msg.planSteps) }
                }
                val batchCount = route.optInt("batch_count", 6).coerceIn(1, 12)
                val intent = Intent(ctx, FbBrowserActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(FbBrowserActivity.EXTRA_AUTO_PROMPT, postPrompt)
                    putExtra(FbBrowserActivity.EXTRA_AUTO_BATCH, batchCount)
                    putExtra(FbBrowserActivity.EXTRA_CHAT_MSG_ID, msg.id)
                }
                ctx.startActivity(intent)
                return
            }

            val svc = HymAccessibilityService.instance
            if (svc == null) {
                postSystemReport(ctx, "⚠️ আগে Accessibility Settings থেকে 'HYM AI Engine' চালু করো।")
                return
            }
            updatePlanState(ctx, msg.id, "approved")
            onBackground()
            val cleanGoal = route.optString("clean_goal").ifBlank { msg.planSteps.ifBlank { msg.text } }
            AgentEngine.executePreparedRoute(svc, route, cleanGoal, msg.id)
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
    private fun trimSession(s: ChatSession) {
        while (s.messages.size > 50) s.messages.removeAt(0)
    }

    @Synchronized
    private fun buildRecentChatContext(ctx: Context, sessionId: String): String {
        ensureLoaded(ctx)
        val s = sessions.firstOrNull { it.id == sessionId } ?: return ""
        return s.messages.filter { it.text != "ভাবছি..." }.takeLast(8).joinToString("\n") { m ->
            val who = if (m.isUser) "User" else "AI"
            val extra = if (m.planSteps.isNotBlank()) " [Plan(${m.planState}): ${m.planSteps.replace("\n", "; ")}]" else ""
            "$who: ${m.text.take(220)}$extra"
        }
    }

    @Synchronized
    private fun replaceThinking(ctx: Context, id: Long, newText: String, meta: String?) {
        ensureLoaded(ctx)
        val updated = ChatMessage(id = id, isUser = false, text = newText, meta = meta ?: "✦ HYM AI")
        replaceMessageExact(ctx, id, updated)
        mainHandler.post { sheetReplyListener?.invoke(newText, null) }
    }

    @Synchronized
    private fun replaceMessageExact(ctx: Context, id: Long, msg: ChatMessage) {
        ensureLoaded(ctx)
        for (s in sessions) {
            val idx = s.messages.indexOfFirst { it.id == id }
            if (idx != -1) {
                s.messages[idx] = msg
                persistAndNotify(ctx)
                return
            }
        }
        val cur = currentSession(ctx)
        cur.messages.add(msg)
        persistAndNotify(ctx)
    }
}
