package com.hym.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ConfigStore {
    private const val PREFS = "hym_ai_prefs"
    private const val K_GROQ = "groq_keys"
    private const val K_GEMINI = "gemini_keys"
    private const val K_OR = "or_keys"
    private const val K_STEPS = "max_steps"
    private const val K_VISION = "vision_enabled"
    private const val K_SMART = "smart_first"
    private const val K_ALWAYS_ASK = "always_ask"
    private const val K_VOICE_LANG = "voice_lang"
    private const val K_PILL_ON = "floating_pill_on"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val logs = ArrayDeque<String>()
    private var logListener: ((String) -> Unit)? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun save(
        ctx: Context,
        groqRaw: String,
        geminiRaw: String,
        orRaw: String,
        maxSteps: Int,
        visionEnabled: Boolean,
        smartFirst: Boolean,
        alwaysAsk: Boolean
    ) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_GROQ, groqRaw.trim())
            .putString(K_GEMINI, geminiRaw.trim())
            .putString(K_OR, orRaw.trim())
            .putInt(K_STEPS, maxSteps.coerceIn(8, 80))
            .putBoolean(K_VISION, visionEnabled)
            .putBoolean(K_SMART, smartFirst)
            .putBoolean(K_ALWAYS_ASK, alwaysAsk)
            .apply()
        AiClient.clearModelCache()
    }

    fun getGroqRaw(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_GROQ, "") ?: ""

    fun getGeminiRaw(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_GEMINI, "") ?: ""

    fun getOrRaw(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_OR, "") ?: ""

    fun getMaxSteps(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(K_STEPS, 25)

    fun isVisionEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_VISION, true)

    fun isSmartFirst(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_SMART, true)

    fun isAlwaysAsk(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ALWAYS_ASK, false)

    fun getVoiceLang(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_VOICE_LANG, "bn-BD") ?: "bn-BD"

    fun toggleVoiceLang(ctx: Context): String {
        val next = if (getVoiceLang(ctx).startsWith("bn")) "en-US" else "bn-BD"
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(K_VOICE_LANG, next).apply()
        return next
    }

    fun isPillEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_PILL_ON, false)

    fun setPillEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_PILL_ON, enabled).apply()
    }

    fun parseKeys(raw: String): List<String> =
        raw.split(Regex("[,\\s\\n]+"))
            .map { it.trim() }
            .filter { it.length >= 10 }
            .distinct()

    fun getGroqKeys(ctx: Context): List<String> = parseKeys(getGroqRaw(ctx))
    fun getGeminiKeys(ctx: Context): List<String> = parseKeys(getGeminiRaw(ctx))
    fun getOrKeys(ctx: Context): List<String> = parseKeys(getOrRaw(ctx))

    fun hasAnyKey(ctx: Context): Boolean =
        getGroqKeys(ctx).isNotEmpty() || getGeminiKeys(ctx).isNotEmpty() || getOrKeys(ctx).isNotEmpty()

    @Synchronized
    fun log(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        logs.addLast(line)
        while (logs.size > 180) logs.removeFirst()
        val snapshot = logs.joinToString("\n")
        mainHandler.post { logListener?.invoke(snapshot) }
    }

    @Synchronized
    fun clearLogs() {
        logs.clear()
        mainHandler.post { logListener?.invoke("Logs cleared.") }
    }

    @Synchronized
    fun getAllLogs(): String =
        if (logs.isEmpty()) "HYM AI v3.0 Liquid Glass Ready." else logs.joinToString("\n")

    fun setLogListener(listener: ((String) -> Unit)?) {
        logListener = listener
        if (listener != null) {
            listener.invoke(getAllLogs())
        }
    }
}
