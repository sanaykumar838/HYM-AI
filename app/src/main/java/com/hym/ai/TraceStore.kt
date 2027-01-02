package com.hym.ai

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class XrayStep(
    val step: Int,
    val time: String,
    val pkg: String,
    val seenSample: String,
    val engine: String,
    val action: String,
    val reason: String,
    val screenChanged: String
)

object TraceStore {
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var currentGoal: String = ""
    private var currentStatus: String = "Idle"
    private val steps = ArrayList<XrayStep>()

    @Synchronized
    fun startRun(goal: String) {
        currentGoal = goal.take(180)
        currentStatus = "Running"
        steps.clear()
    }

    @Synchronized
    fun recordStep(
        step: Int,
        pkg: String,
        uiLines: List<String>,
        engine: String,
        action: String,
        reason: String,
        changed: String
    ) {
        val sample = uiLines.take(8).joinToString(" | ").take(240)
        steps.add(
            XrayStep(
                step = step,
                time = fmt.format(Date()),
                pkg = pkg,
                seenSample = sample.ifBlank { "(empty screen)" },
                engine = engine,
                action = action,
                reason = reason.take(100),
                screenChanged = changed
            )
        )
        while (steps.size > 40) steps.removeAt(0)
    }

    @Synchronized
    fun finishRun(status: String) {
        currentStatus = status.take(160)
    }

    @Synchronized
    fun buildReport(): String {
        val sb = StringBuilder()
        sb.append("=== HYM AI v4.0 X-RAY REPORT ===\n")
        sb.append("Goal: ").append(currentGoal.ifBlank { "(none)" }).append("\n")
        sb.append("Status: ").append(currentStatus).append("\n")
        sb.append("Steps recorded: ").append(steps.size).append("\n\n")
        for (s in steps) {
            sb.append("#").append(s.step).append(" [").append(s.time).append("] ")
                .append(s.pkg).append(" | Changed: ").append(s.screenChanged).append("\n")
            sb.append("  AI(").append(s.engine).append("): ").append(s.action)
                .append(" — ").append(s.reason).append("\n")
            sb.append("  Seen: ").append(s.seenSample).append("\n")
        }
        sb.append("\n--- Recent Logs ---\n")
        sb.append(ConfigStore.getAllLogs().lines().takeLast(25).joinToString("\n"))
        return sb.toString()
    }
}
