package com.hym.ai

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class AiReply(val json: JSONObject, val engine: String)

object AiClient {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(32, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val FALLBACK_GROQ_FAST = listOf(
        "openai/gpt-oss-20b",
        "llama-3.3-70b-versatile",
        "openai/gpt-oss-120b"
    )
    private val FALLBACK_GROQ_SMART = listOf(
        "llama-3.3-70b-versatile",
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b"
    )
    private val FALLBACK_GEMINI_FAST = listOf(
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-3.8-flash"
    )
    private val FALLBACK_GEMINI_SMART = listOf(
        "gemini-helium",
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-2.5-flash"
    )
    private val FALLBACK_OR_TEXT = listOf("openrouter/free")
    private val FALLBACK_OR_VISION = listOf("openrouter/free")

    @Volatile private var cachedGroqFast: List<String>? = null
    @Volatile private var cachedGroqSmart: List<String>? = null
    @Volatile private var cachedGeminiFast: List<String>? = null
    @Volatile private var cachedGeminiSmart: List<String>? = null
    @Volatile private var cachedOrTextModels: List<String>? = null
    @Volatile private var cachedOrVisionModels: List<String>? = null

    private val deadModels: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val noThinkingConfigModels: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    private val gemCursor = AtomicInteger(0)
    private val groqCursor = AtomicInteger(0)
    private val orCursor = AtomicInteger(0)

    fun clearModelCache() {
        cachedGroqFast = null
        cachedGroqSmart = null
        cachedGeminiFast = null
        cachedGeminiSmart = null
        cachedOrTextModels = null
        cachedOrVisionModels = null
        deadModels.clear()
        noThinkingConfigModels.clear()
        cooldownUntil.clear()
    }

    private fun isOnCooldown(tag: String): Boolean {
        val until = cooldownUntil[tag] ?: return false
        return System.currentTimeMillis() < until
    }

    private fun setCooldown(tag: String, seconds: Long) {
        cooldownUntil[tag] = System.currentTimeMillis() + (seconds * 1000L)
    }

    private fun getGroqModels(keys: List<String>, smartBrain: Boolean): List<String> {
        if (smartBrain && cachedGroqSmart != null) return cachedGroqSmart!!
        if (!smartBrain && cachedGroqFast != null) return cachedGroqFast!!

        val discovered = ArrayList<String>()
        for (apiKey in keys.take(3)) {
            try {
                val req = Request.Builder()
                    .url("https://api.groq.com/openai/v1/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                        val skip = listOf(
                            "whisper", "tts", "orpheus", "guard", "safeguard",
                            "embed", "moderation", "playai", "compound", "speech"
                        )
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                                val low = id.lowercase()
                                if (id.isNotEmpty() && skip.none { low.contains(it) }) {
                                    discovered.add(id)
                                }
                            }
                        }
                    }
                }
                if (discovered.isNotEmpty()) break
            } catch (_: Exception) {
            }
        }

        val fastPrefs = listOf("gpt-oss-20b", "8b", "qwen", "70b", "gpt-oss-120b", "llama")
        val smartPrefs = listOf("70b", "gpt-oss-120b", "qwen", "llama-4", "gpt-oss-20b", "llama")

        val fastSorted = discovered.sortedBy { id ->
            val low = id.lowercase()
            val idx = fastPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) fastPrefs.size else idx
        }
        val smartSorted = discovered.sortedBy { id ->
            val low = id.lowercase()
            val idx = smartPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) smartPrefs.size else idx
        }

        cachedGroqFast = if (fastSorted.isNotEmpty()) fastSorted.take(5) else FALLBACK_GROQ_FAST
        cachedGroqSmart = if (smartSorted.isNotEmpty()) smartSorted.take(5) else FALLBACK_GROQ_SMART
        return if (smartBrain) cachedGroqSmart!! else cachedGroqFast!!
    }

    private fun getGeminiModels(keys: List<String>, smartBrain: Boolean): List<String> {
        if (smartBrain && cachedGeminiSmart != null) return cachedGeminiSmart!!
        if (!smartBrain && cachedGeminiFast != null) return cachedGeminiFast!!

        val discovered = ArrayList<String>()
        for (apiKey in keys.take(3)) {
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models")
                        val skip = listOf(
                            "tts", "image", "live", "transcribe", "embed", "aqa",
                            "nano-banana", "imagen", "veo", "genie", "omni", "audio",
                            "robotics", "computer-use", "pro"
                        )
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                val name = obj.optString("name").removePrefix("models/")
                                val methods = obj.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                                val low = name.lowercase()
                                if (name.isNotEmpty() &&
                                    methods.contains("generateContent") &&
                                    low.startsWith("gemini-") &&
                                    skip.none { low.contains(it) }
                                ) {
                                    discovered.add(name)
                                }
                            }
                        }
                    }
                }
                if (discovered.isNotEmpty()) break
            } catch (_: Exception) {
            }
        }

        val fastPrefs = listOf(
            "3.5-flash-lite", "3.1-flash-lite", "2.5-flash-lite",
            "2.5-flash", "3.6-flash", "3.8-flash", "hydrogen", "helium", "flash"
        )
        val smartPrefs = listOf(
            "helium", "hydrogen", "3.8-flash", "3.6-flash",
            "2.5-flash", "3-flash", "3.5-flash-lite", "2.5-flash-lite", "flash"
        )

        val fastSorted = discovered.sortedBy { id ->
            val low = id.lowercase()
            val idx = fastPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) fastPrefs.size else idx
        }
        val smartSorted = discovered.sortedBy { id ->
            val low = id.lowercase()
            val idx = smartPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) smartPrefs.size else idx
        }

        cachedGeminiFast = if (fastSorted.isNotEmpty()) fastSorted.take(5) else FALLBACK_GEMINI_FAST
        cachedGeminiSmart = if (smartSorted.isNotEmpty()) smartSorted.take(5) else FALLBACK_GEMINI_SMART
        return if (smartBrain) cachedGeminiSmart!! else cachedGeminiFast!!
    }

    private fun ensureOpenRouterModels() {
        if (cachedOrTextModels != null && cachedOrVisionModels != null) return
        val textList = ArrayList<String>()
        val visList = ArrayList<String>()
        try {
            val req = Request.Builder()
                .url("https://openrouter.ai/api/v1/models")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                    val bad = listOf("lyria", "imagen", "flux", "audio", "tts", "whisper", "embed", "video", "music")
                    val slow = listOf("thinking", "reasoning", "r1", "qwq", "omni")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val m = arr.optJSONObject(i) ?: continue
                            val id = m.optString("id")
                            val low = id.lowercase()
                            if (!id.endsWith(":free") || bad.any { low.contains(it) } || slow.any { low.contains(it) }) {
                                continue
                            }
                            val arch = m.optJSONObject("architecture")
                            val outMods = arch?.optJSONArray("output_modalities")?.toString().orEmpty()
                            if (outMods.isNotEmpty() && !outMods.contains("text")) continue
                            val inMods = arch?.optJSONArray("input_modalities")?.toString().orEmpty()
                            val modality = arch?.optString("modality").orEmpty().lowercase()
                            if (inMods.contains("image") || modality.contains("image")) {
                                visList.add(id)
                            }
                            textList.add(id)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        val tPrefs = listOf("gpt-oss", "qwen", "llama", "gemma", "mistral")
        val vPrefs = listOf("qwen", "gemma", "gemini", "llama", "pixtral")
        textList.sortBy { id ->
            val low = id.lowercase()
            val idx = tPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) tPrefs.size else idx
        }
        visList.sortBy { id ->
            val low = id.lowercase()
            val idx = vPrefs.indexOfFirst { low.contains(it) }
            if (idx == -1) vPrefs.size else idx
        }
        cachedOrTextModels = (textList.take(4) + "openrouter/free").distinct().ifEmpty { FALLBACK_OR_TEXT }
        cachedOrVisionModels = (visList.take(4) + "openrouter/free").distinct().ifEmpty { FALLBACK_OR_VISION }
    }

    fun chatAndPlan(
        ctx: Context,
        userText: String,
        recentChat: String,
        savedMemory: String,
        screenContext: String,
        imageJpegB64: String? = null,
        onStatus: (String) -> Unit
    ): AiReply {
        val screenBlock = if (screenContext.isNotBlank()) "\nCURRENT/LAST SCREEN:\n$screenContext" else ""
        val imgHint = if (imageJpegB64 != null) "\nUSER ATTACHED AN IMAGE. Examine the image carefully to answer." else ""
        val vaultStats = GroupVault.getStats(ctx)
        val prompt = """
You are HYM AI v4.0, an intelligent personal Android Super-Agent speaking Bangla/Banglish/English matching the user. Address user informally as 'তুমি' in Bangla.
Return ONLY valid JSON.

USER MEMORY (nicknames/facts): $savedMemory
FB GROUP VAULT STATUS: total=${vaultStats.total}, pending=${vaultStats.pending}, posted=${vaultStats.posted}
RECENT CHAT:
$recentChat$screenBlock$imgHint

USER MESSAGE: $userText

Choose ONE mode:
1. "chat" -> normal conversation, answering questions, analyzing attached image, or explaining/writing replies based on CURRENT/LAST SCREEN.
{"mode":"chat","reply":"concise helpful reply"}

2. "memory_save" -> user explicitly asks to remember a nickname, phone number, or personal fact.
{"mode":"memory_save","memory_key":"Boss","memory_value":"017...","reply":"মনে রাখলাম! এখন থেকে বস বললেই এটা ব্যবহার করবো।"}

3. "plan" -> user wants an action performed on the Android phone (or is modifying a previous unexecuted plan in RECENT CHAT).
{"mode":"plan","reply":"short friendly confirmation","plan_summary":"1. ...\n2. ...","steps":["sub-goal 1","sub-goal 2"],"sensitive":true,"pipeline":"...","query":"","index":1,"contact":"","contact_alt":"","message":"","app":"","hour":7,"minute":0,"label":"","phone":"","batch_count":6,"post_prompt":"","clean_goal":""}

Supported pipelines for mode="plan":
- "fb_group_campaign": Post to Facebook groups from the saved Group Vault (batch_count default 6-7, post_prompt = base hook/topic/post text in Bangla/English). [sensitive=true]
- "yt_to_whatsapp": YouTube search + send link via WhatsApp (query, index, contact, contact_alt, message) [sensitive=true]
- "yt_play": Search & play YouTube video (query, index) [sensitive=false]
- "whatsapp_msg": Send WhatsApp message (contact, contact_alt, message) [sensitive=true]
- "app_search": Search inside Facebook, FB Lite, Instagram, YouTube, Play Store, Google (app, query) [sensitive=false]
- "open_app": Open any app (app) [sensitive=false]
- "playstore_search": Play Store search (query) [sensitive=false]
- "web_search": Google web search (query) [sensitive=false]
- "dial": Call someone (contact, contact_alt, phone) [sensitive=true]
- "alarm": Set alarm (hour, minute, label) [sensitive=false]
- "ui_agent": Complex multi-step tasks (e.g. open FB Lite -> Your Groups -> scroll_and_collect A-Z list -> send_whatsapp; or Telegram/Instagram/cross-app workflows) (clean_goal, steps) [sensitive=true if sending/posting/deleting/paying else false]

Rules:
- Whenever user asks to post in Facebook groups (e.g. "group post koro", "৬-৭ টা গ্রুপে পোস্ট করো"), ALWAYS use pipeline="fb_group_campaign" with batch_count (default 6) and a well-written post_prompt!
- For "ui_agent" tasks, ALWAYS break into 2-5 clear milestones in "steps".
- Always set BOTH "contact" and "contact_alt" (English + Bangla spelling) for contacts.
- Keep "reply" and "plan_summary" short, crisp, and natural.
        """.trimIndent()

        if (imageJpegB64 != null) {
            return callVisionPool(ctx, prompt, imageJpegB64, "mode", smartBrain = true, onStatus = onStatus)
        }

        return callTextPool(
            ctx = ctx,
            prompt = prompt,
            maxTokens = 900,
            requireKey = "mode",
            smartBrain = true,
            onStatus = onStatus
        )
    }

    /**
     * Generates a natural, human-like unique variation of a Facebook group post
     * so 6-7 posts never look like identical copy-paste spam.
     */
    fun rewritePostForGroup(
        ctx: Context,
        basePrompt: String,
        groupName: String,
        variantIndex: Int
    ): String {
        return try {
            val prompt = """
Rewrite this Facebook group post into a natural, human-sounding unique variation #$variantIndex for the group "$groupName".
Keep the EXACT core message, hook, and language (Bangla/Banglish/English) of the original prompt.
Change phrasing, sentence opening, and structure slightly so it does not look copy-pasted.
Do NOT include external URLs unless explicitly present in the original. Keep it engaging and concise (2-5 short lines).
Return ONLY JSON: {"post":"rewritten post text"}

ORIGINAL POST / TOPIC:
$basePrompt
            """.trimIndent()
            val reply = callTextPool(
                ctx = ctx,
                prompt = prompt,
                maxTokens = 550,
                requireKey = "post",
                smartBrain = false,
                onStatus = {}
            )
            reply.json.optString("post").trim().ifBlank { basePrompt }
        } catch (_: Exception) {
            basePrompt
        }
    }

    /**
     * Goal-Drift Critic (Actor-Critic Self-Correction):
     * Checks every few steps whether the agent drifted off-track (e.g. stuck in Search bar instead of Groups).
     */
    fun evaluateGoalDrift(
        ctx: Context,
        goal: String,
        checklistBlock: String,
        history: List<String>,
        uiLines: List<String>,
        pkg: String,
        onStatus: (String) -> Unit
    ): JSONObject? {
        return try {
            val prompt = """
Android Agent CRITIC (Self-Correction Judge). Return ONLY JSON.
GOAL: $goal
CHECKLIST: $checklistBlock
CURRENT APP: $pkg
RECENT ACTIONS: ${history.takeLast(5).joinToString(" -> ")}
CURRENT SCREEN (top elements):
${uiLines.take(22).joinToString("\n")}

Question: Is the agent moving toward the true GOAL, or did it drift into the WRONG screen (e.g., opened Search bar or random post/group instead of 'Your Groups' menu)?
Return JSON:
{"on_track":true,"advice":"short correction if off_track","suggested_action":"continue|back|open_deep_link|need_vision","target":""}
            """.trimIndent()
            val reply = callTextPool(
                ctx = ctx,
                prompt = prompt,
                maxTokens = 260,
                requireKey = "on_track",
                smartBrain = false,
                onStatus = onStatus
            )
            reply.json
        } catch (_: Exception) {
            null
        }
    }

    fun cleanCollectedList(
        ctx: Context,
        rawItems: List<String>,
        filterHint: String,
        sortAz: Boolean
    ): List<String> {
        return try {
            val joined = rawItems.take(40).joinToString("\n")
            val prompt = """
Filter this raw OCR/UI text extracted from an Android screen.
Keep ONLY genuine items matching: "$filterHint".
Remove UI buttons, navigation tabs, timestamps, member/post counts, subtitles, and duplicate fragments.
${if (sortAz) "Sort the kept items alphabetically A-Z." else "Keep original order."}
Return ONLY JSON: {"items":["Item 1","Item 2"]}

RAW LINES:
$joined
            """.trimIndent()

            val reply = callTextPool(
                ctx = ctx,
                prompt = prompt,
                maxTokens = 1600,
                requireKey = "items",
                smartBrain = false,
                onStatus = {}
            )
            val arr = reply.json.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.length >= 2) out.add(s)
            }
            out
        } catch (e: Exception) {
            ConfigStore.log("[COLLECT clean skip] ${e.message}")
            emptyList()
        }
    }

    fun replanWhenStuck(
        ctx: Context,
        goal: String,
        checklistBlock: String,
        scratchpad: String,
        playbook: String,
        history: List<String>,
        uiLines: List<String>,
        pkg: String,
        onStatus: (String) -> Unit
    ): AiReply {
        val pb = if (playbook.isNotBlank()) "\nPLAYBOOK: $playbook" else ""
        val prompt = """
Android Super-Agent STUCK RECOVERY (Smart Brain). Return ONLY JSON.
GOAL: $goal
CHECKLIST: $checklistBlock
SCRATCHPAD: ${scratchpad.ifBlank { "empty" }}$pb
APP: $pkg
RECENT FAILED STEPS: ${history.takeLast(5).joinToString(" -> ")}
CURRENT UI:
${uiLines.take(36).joinToString("\n")}

Analyze WHY the agent is stuck and pick the best recovery action (tap_id, open_deep_link, ocr_scan, scroll_and_collect, send_whatsapp, scroll_down, back, open_app, need_vision, or done).
Return JSON:
{"recovery_tip":"1 short sentence strategy","action":"tap_id|open_deep_link|ocr_scan|scroll_and_collect|send_whatsapp|scroll_down|back|open_app|need_vision|done","id":0,"target":"","app":"","reason":"short reason"}
        """.trimIndent()

        return callTextPool(
            ctx = ctx,
            prompt = prompt,
            maxTokens = 450,
            requireKey = "action",
            smartBrain = true,
            onStatus = onStatus
        )
    }

    fun decideUiStep(
        ctx: Context,
        goal: String,
        checklistBlock: String,
        scratchpad: String,
        playbook: String,
        memory: String,
        lastFeedback: String,
        history: List<String>,
        uiLines: List<String>,
        pkg: String,
        allowVision: Boolean,
        onStatus: (String) -> Unit
    ): AiReply {
        val uiBlock = uiLines.joinToString("\n")
        val fb = if (lastFeedback.isNotBlank()) "\nLAST: $lastFeedback" else ""
        val pad = if (scratchpad.isNotBlank()) "\nNOTES (use @key in tools): $scratchpad" else ""
        val chk = if (checklistBlock.isNotBlank()) "\nCHECKLIST: $checklistBlock" else ""
        val pb = if (playbook.isNotBlank()) "\nPLAYBOOK: $playbook" else ""
        val vis = if (allowVision) "Use need_vision ONLY if target icon (like ≡ menu) has no text/OCR label." else "No need_vision."

        val prompt = """
Android Super-Agent. Pick 1 next action. Return ONLY JSON.
GOAL: $goal$chk$pad$pb
APP: $pkg | MEMO: ${memory.ifBlank { "start" }}$fb
RECENT: ${history.takeLast(4).joinToString(" -> ").ifBlank { "none" }}
UI (B=Btn, IN=Input, T=Text, OCR=OfflineText, @x,y=pos%):
$uiBlock

Rules:
- Focus on current [>] checklist step. Add "step_done":true when that step finishes.
- NEVER use the Search bar when the goal asks for YOUR joined groups—open ≡ Menu or call open_deep_link('fb_lite_groups') / need_vision!
- To collect a long scrollable list, navigate to the list first, then call "scroll_and_collect" ONCE!
- To send WhatsApp messages or collected @key lists, call "send_whatsapp" directly!
- If screen text is missing on a canvas app, call "ocr_scan" (free offline) before "need_vision".
- NEVER paste/type/send the same message twice—once sent, return done immediately!
- $vis

Actions:
{"memory":"short note","save_note":"","step_done":false,"action":"tap_id","id":12,"reason":"5 words"}
{"memory":"...","action":"tap_and_type","id":5,"text":"abc","submit":true,"reason":"..."}
{"memory":"...","action":"tap_and_paste","id":9,"reason":"..."}
{"memory":"...","action":"open_app","app":"fb lite","reason":"..."}
{"memory":"...","action":"open_deep_link","target":"fb_lite_groups","reason":"..."}
{"memory":"...","action":"ocr_scan","reason":"read canvas text offline"}
{"memory":"...","action":"scroll_and_collect","max_scrolls":10,"sort_az":true,"filter_hint":"Facebook group names","save_as":"groups","reason":"collect all groups A-Z"}
{"memory":"...","action":"send_whatsapp","contact":"Suman","contact_alt":"সুমন","message":"Group List:\n@groups","reason":"send list via WhatsApp"}
{"memory":"...","action":"copy_text","text":"@groups","reason":"copy list"}
{"memory":"...","action":"scroll_down","reason":"..."}
{"memory":"...","action":"scroll_up","reason":"..."}
{"memory":"...","action":"back","reason":"..."}
{"memory":"...","action":"wait","seconds":2,"reason":"..."}
{"memory":"...","action":"need_vision","reason":"..."}
{"memory":"done","action":"done","reason":"..."}
        """.trimIndent()
        return callTextPool(
            ctx = ctx,
            prompt = prompt,
            maxTokens = 360,
            requireKey = "action",
            smartBrain = false,
            onStatus = onStatus
        )
    }

    fun decideSomVisionAction(
        ctx: Context,
        goal: String,
        memory: String,
        history: List<String>,
        somFrame: SomFrame,
        onStatus: (String) -> Unit
    ): AiReply? {
        val prompt = """
Android Set-of-Mark Vision Agent. Look at the numbered cyan/green badges [1], [2], ... drawn on the screenshot.
Pick 1 next action. Return ONLY JSON.
GOAL: $goal
MEMO: $memory
RECENT: ${history.takeLast(4).joinToString(" -> ").ifBlank { "none" }}
MARKS: ${somFrame.markLegend.take(550)}

Prefer "tap_mark" with exact badge number! Fallback to "tap" (x,y 0-1000) only if target has no badge.
Actions:
{"memory":"...","action":"tap_mark","mark":7,"reason":"tap top-right menu icon"}
{"memory":"...","action":"tap","x":500,"y":500,"reason":"..."}
{"memory":"...","action":"type","text":"...","submit":true,"reason":"..."}
{"memory":"...","action":"scroll_down","reason":"..."}
{"memory":"...","action":"back","reason":"..."}
{"memory":"done","action":"done","reason":"..."}
        """.trimIndent()

        return try {
            callVisionPool(ctx, prompt, somFrame.jpegB64, "action", smartBrain = false, onStatus = onStatus)
        } catch (_: Exception) {
            null
        }
    }

    private fun callVisionPool(
        ctx: Context,
        prompt: String,
        jpegB64: String,
        requireKey: String,
        smartBrain: Boolean,
        onStatus: (String) -> Unit
    ): AiReply {
        var lastErr = "No Vision API key (add Gemini or OpenRouter key)"
        val gemKeys = ConfigStore.getGeminiKeys(ctx)
        if (gemKeys.isNotEmpty()) {
            val models = getGeminiModels(gemKeys, smartBrain)
            val startIdx = Math.floorMod(gemCursor.getAndIncrement(), gemKeys.size)
            for (offset in gemKeys.indices) {
                val ki = (startIdx + offset) % gemKeys.size
                val key = gemKeys[ki]
                if (isOnCooldown("gem_key:$ki")) continue
                for (model in models) {
                    val mTag = "gem:$ki:$model"
                    if (deadModels.contains("gem:$model") || isOnCooldown(mTag)) continue
                    try {
                        onStatus("👁 Vision: Gem#${ki + 1}...")
                        val obj = callGemini(key, model, prompt, jpegB64, requireKey, smartBrain, if (smartBrain) 1800 else 500)
                        return AiReply(obj, "👁Gem#${ki + 1}:$model")
                    } catch (e: Exception) {
                        lastErr = "Gem#${ki + 1}($model): ${e.message}"
                        handleFailure("gem", ki, model, e.message.orEmpty())
                    }
                }
            }
        }

        val orKeys = ConfigStore.getOrKeys(ctx)
        if (orKeys.isNotEmpty()) {
            ensureOpenRouterModels()
            val models = cachedOrVisionModels ?: FALLBACK_OR_VISION
            val startIdx = Math.floorMod(orCursor.getAndIncrement(), orKeys.size)
            for (offset in orKeys.indices) {
                val ki = (startIdx + offset) % orKeys.size
                val key = orKeys[ki]
                if (isOnCooldown("or_key:$ki")) continue
                for (model in models) {
                    val mTag = "orv:$ki:$model"
                    if (deadModels.contains("orv:$model") || isOnCooldown(mTag)) continue
                    try {
                        onStatus("👁 Vision: OR#${ki + 1}...")
                        val contentArr = JSONArray().apply {
                            put(JSONObject().put("type", "text").put("text", prompt))
                            put(
                                JSONObject().put("type", "image_url").put(
                                    "image_url",
                                    JSONObject().put("url", "data:image/jpeg;base64,$jpegB64")
                                )
                            )
                        }
                        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", contentArr))
                        val obj = callOpenAiCompat(
                            url = "https://openrouter.ai/api/v1/chat/completions",
                            key = key,
                            model = model,
                            messages = messages,
                            maxTokens = if (smartBrain) 900 else 320,
                            requireKey = requireKey,
                            isOpenRouter = true
                        )
                        return AiReply(obj, "👁OR#${ki + 1}:${model.substringAfterLast('/')}")
                    } catch (e: Exception) {
                        lastErr = "OR#${ki + 1}($model): ${e.message}"
                        handleFailure("orv", ki, model, e.message.orEmpty())
                    }
                }
            }
        }
        throw RuntimeException("Vision failed ($lastErr)")
    }

    private fun callTextPool(
        ctx: Context,
        prompt: String,
        maxTokens: Int,
        requireKey: String,
        smartBrain: Boolean,
        onStatus: (String) -> Unit
    ): AiReply {
        val smartFirst = ConfigStore.isSmartFirst(ctx)
        val order = if (smartBrain || smartFirst) {
            listOf("gemini", "groq", "openrouter")
        } else {
            listOf("groq", "gemini", "openrouter")
        }
        var lastErr = "No API keys configured"
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", prompt))

        for (provider in order) {
            when (provider) {
                "gemini" -> {
                    val gemKeys = ConfigStore.getGeminiKeys(ctx)
                    if (gemKeys.isNotEmpty()) {
                        val models = getGeminiModels(gemKeys, smartBrain)
                        val startIdx = Math.floorMod(gemCursor.getAndIncrement(), gemKeys.size)
                        for (offset in gemKeys.indices) {
                            val ki = (startIdx + offset) % gemKeys.size
                            val key = gemKeys[ki]
                            if (isOnCooldown("gem_key:$ki")) continue
                            for (model in models) {
                                val mTag = "gem:$ki:$model"
                                if (deadModels.contains("gem:$model") || isOnCooldown(mTag)) continue
                                try {
                                    val tag = if (smartBrain) "🧠 Brain" else "⚡ Fast"
                                    onStatus("$tag: Gem#${ki + 1}...")
                                    val gemMax = if (smartBrain) maxOf(maxTokens, 2048) else maxOf(maxTokens, 520)
                                    val obj = callGemini(key, model, prompt, null, requireKey, smartBrain, gemMax)
                                    val prefix = if (smartBrain) "🧠Gem" else "Gem"
                                    return AiReply(obj, "$prefix#${ki + 1}:$model")
                                } catch (e: Exception) {
                                    val msg = e.message.orEmpty()
                                    lastErr = "Gem#${ki + 1}($model): $msg"
                                    handleFailure("gem", ki, model, msg)
                                    if (msg.contains("HTTP 401") || msg.contains("HTTP 403")) break
                                }
                            }
                        }
                    }
                }
                "groq" -> {
                    val groqKeys = ConfigStore.getGroqKeys(ctx)
                    if (groqKeys.isNotEmpty()) {
                        val models = getGroqModels(groqKeys, smartBrain)
                        val startIdx = Math.floorMod(groqCursor.getAndIncrement(), groqKeys.size)
                        for (offset in groqKeys.indices) {
                            val ki = (startIdx + offset) % groqKeys.size
                            val key = groqKeys[ki]
                            if (isOnCooldown("groq_key:$ki")) continue
                            for (model in models) {
                                val mTag = "groq:$ki:$model"
                                if (deadModels.contains("groq:$model") || isOnCooldown(mTag)) continue
                                try {
                                    onStatus("AI: Groq#${ki + 1}...")
                                    val obj = callOpenAiCompat(
                                        url = "https://api.groq.com/openai/v1/chat/completions",
                                        key = key,
                                        model = model,
                                        messages = messages,
                                        maxTokens = maxTokens,
                                        requireKey = requireKey,
                                        isOpenRouter = false
                                    )
                                    return AiReply(obj, "Groq#${ki + 1}:${model.substringAfterLast('/').take(14)}")
                                } catch (e: Exception) {
                                    val msg = e.message.orEmpty()
                                    lastErr = "Groq#${ki + 1}($model): $msg"
                                    handleFailure("groq", ki, model, msg)
                                    if (msg.contains("HTTP 401")) break
                                }
                            }
                        }
                    }
                }
                "openrouter" -> {
                    val orKeys = ConfigStore.getOrKeys(ctx)
                    if (orKeys.isNotEmpty()) {
                        ensureOpenRouterModels()
                        val models = cachedOrTextModels ?: FALLBACK_OR_TEXT
                        val startIdx = Math.floorMod(orCursor.getAndIncrement(), orKeys.size)
                        for (offset in orKeys.indices) {
                            val ki = (startIdx + offset) % orKeys.size
                            val key = orKeys[ki]
                            if (isOnCooldown("or_key:$ki")) continue
                            for (model in models) {
                                val mTag = "or:$ki:$model"
                                if (deadModels.contains("or:$model") || isOnCooldown(mTag)) continue
                                try {
                                    onStatus("AI: OR#${ki + 1}...")
                                    val obj = callOpenAiCompat(
                                        url = "https://openrouter.ai/api/v1/chat/completions",
                                        key = key,
                                        model = model,
                                        messages = messages,
                                        maxTokens = maxTokens,
                                        requireKey = requireKey,
                                        isOpenRouter = true
                                    )
                                    return AiReply(obj, "OR#${ki + 1}:${model.substringAfterLast('/').take(14)}")
                                } catch (e: Exception) {
                                    val msg = e.message.orEmpty()
                                    lastErr = "OR#${ki + 1}($model): $msg"
                                    handleFailure("or", ki, model, msg)
                                    if (msg.contains("HTTP 401")) break
                                }
                            }
                        }
                    }
                }
            }
        }

        throw RuntimeException("All providers busy/failed ($lastErr)")
    }

    private fun handleFailure(prov: String, keyIdx: Int, model: String, msg: String) {
        val mTag = "$prov:$keyIdx:$model"
        when {
            msg.contains("HTTP 404") -> deadModels.add("$prov:$model")
            msg.contains("HTTP 401") || msg.contains("HTTP 403") -> setCooldown("${prov}_key:$keyIdx", 600L)
            msg.contains("HTTP 429") || msg.contains("HTTP 503") || msg.contains("HTTP 500") -> setCooldown(mTag, 65L)
            msg.contains("HTTP 400") -> setCooldown(mTag, 180L)
        }
        ConfigStore.log("Skip $prov#${keyIdx + 1}($model): $msg")
    }

    private fun callOpenAiCompat(
        url: String,
        key: String,
        model: String,
        messages: JSONArray,
        maxTokens: Int,
        requireKey: String,
        isOpenRouter: Boolean
    ): JSONObject {
        val bodyJson = JSONObject()
            .put("model", model)
            .put("temperature", 0.15)
            .put("max_tokens", maxTokens)
            .put("messages", messages)

        val rb = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))

        if (isOpenRouter) {
            rb.header("HTTP-Referer", "https://hym-ai.local")
            rb.header("X-Title", "HYM-AI-Android")
        }

        client.newCall(rb.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val root = JSONObject(raw)
            if (root.has("error")) {
                throw RuntimeException(root.optJSONObject("error")?.optString("message") ?: "API error")
            }
            val msgObj = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val content = msgObj.optString("content", "").ifBlank { msgObj.optString("reasoning", "") }
            return extractJson(content, requireKey)
        }
    }

    private fun callGemini(
        key: String,
        model: String,
        prompt: String,
        jpegB64: String?,
        requireKey: String,
        smartBrain: Boolean,
        maxOutputTokens: Int
    ): JSONObject {
        val tryDisableThinking = !smartBrain &&
            model.contains("flash") &&
            (model.contains("2.5") || model.contains("3.")) &&
            !noThinkingConfigModels.contains(model)

        try {
            return executeGeminiHttp(key, model, prompt, jpegB64, requireKey, tryDisableThinking, smartBrain, maxOutputTokens)
        } catch (e: Exception) {
            if (tryDisableThinking && e.message.orEmpty().contains("HTTP 400")) {
                noThinkingConfigModels.add(model)
                return executeGeminiHttp(key, model, prompt, jpegB64, requireKey, false, smartBrain, maxOutputTokens)
            }
            throw e
        }
    }

    private fun executeGeminiHttp(
        key: String,
        model: String,
        prompt: String,
        jpegB64: String?,
        requireKey: String,
        disableThinking: Boolean,
        smartBrain: Boolean,
        maxOutputTokens: Int
    ): JSONObject {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (jpegB64 != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", jpegB64)
                )
            )
        }

        val genCfg = JSONObject()
            .put("temperature", if (smartBrain) 0.2 else 0.12)
            .put("maxOutputTokens", maxOutputTokens)

        if (model.startsWith("gemini-")) {
            genCfg.put("responseMimeType", "application/json")
        }
        if (disableThinking) {
            genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }

        val bodyJson = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", genCfg)

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val root = JSONObject(raw)
            val respParts = root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            val sb = StringBuilder()
            for (i in 0 until respParts.length()) {
                val p = respParts.optJSONObject(i) ?: continue
                if (!p.optBoolean("thought", false)) {
                    sb.append(p.optString("text", ""))
                }
            }
            val txt = sb.toString().ifBlank { respParts.getJSONObject(0).optString("text", "") }
            return extractJson(txt, requireKey)
        }
    }

    private fun extractJson(raw: String, requireKey: String): JSONObject {
        val noThink = raw.replace(Regex("<think>[\\s\\S]*?</think>"), "")
        val cleaned = noThink.replace(Regex("```(?:json)?|```"), "").trim()

        val candidates = ArrayList<String>()
        var depth = 0
        var start = -1
        var inStr = false
        var esc = false
        for (i in cleaned.indices) {
            val ch = cleaned[i]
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
                    '{' -> {
                        if (depth == 0) start = i
                        depth++
                    }
                    '}' -> {
                        if (depth > 0) {
                            depth--
                            if (depth == 0 && start != -1) {
                                candidates.add(cleaned.substring(start, i + 1))
                                start = -1
                            }
                        }
                    }
                }
            }
        }

        for (cand in candidates.asReversed()) {
            try {
                val obj = JSONObject(cand)
                if (obj.has(requireKey)) return obj
            } catch (_: Exception) {
            }
        }
        throw RuntimeException("No valid JSON ($requireKey)")
    }
}
