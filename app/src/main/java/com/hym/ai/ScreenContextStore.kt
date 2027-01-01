package com.hym.ai

import android.view.accessibility.AccessibilityNodeInfo

object ScreenContextStore {
    @Volatile
    private var lastPackage: String = ""

    @Volatile
    private var lastSummary: String = ""

    @Volatile
    private var lastUpdatedMs: Long = 0L

    fun recordIfSafe(root: AccessibilityNodeInfo?) {
        if (root == null) return
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == "com.hym.ai" || pkg == "com.android.systemui") return
        val now = System.currentTimeMillis()
        if (now - lastUpdatedMs < 1800L) return

        if (PrivacyShield.isSensitiveScreen(root) != null) {
            lastPackage = pkg
            lastSummary = "[Protected by Privacy Shield]"
            lastUpdatedMs = now
            return
        }

        val texts = ArrayList<String>(40)
        val seen = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 24 || texts.size >= 40) return
            if (n.isVisibleToUser && !n.isPassword) {
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val piece = if (t.isNotEmpty()) t else d
                if (piece.length in 2..120 && seen.add(piece)) {
                    texts.add(piece.replace(Regex("\\s+"), " "))
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)

        if (texts.isNotEmpty()) {
            lastPackage = pkg
            lastSummary = texts.joinToString(" | ").take(1400)
            lastUpdatedMs = now
        }
    }

    fun captureLiveNow(service: HymAccessibilityService?): String {
        if (service != null) {
            val root = ScreenReader.findTargetRoot(service)
            if (root != null) {
                val shield = PrivacyShield.isSensitiveScreen(root)
                if (shield != null) return "PRIVACY_SHIELD: $shield"
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && pkg != "com.hym.ai") {
                    lastUpdatedMs = 0L
                    recordIfSafe(root)
                }
            }
        }
        if (lastSummary.isBlank()) return ""
        return "App: $lastPackage\nVisible Text: $lastSummary"
    }

    fun getLastContext(): String {
        if (lastSummary.isBlank()) return ""
        return "App: $lastPackage\nVisible Text: $lastSummary"
    }
}
