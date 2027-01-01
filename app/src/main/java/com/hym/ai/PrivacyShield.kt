package com.hym.ai

import android.view.accessibility.AccessibilityNodeInfo

object PrivacyShield {

    private val BLOCKED_PACKAGES = setOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.mbs.apps.main",
        "com.ucb.upay",
        "com.islamibankbd.cellfin",
        "com.citybank.citytouch",
        "com.bracbank.astha",
        "com.dutchbanglabank.nexuspay",
        "com.ebl.skybanking",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.lastpass.lpandroid",
        "com.binance.dev",
        "com.wallet.crypto.trustapp",
        "com.android.vending.billing"
    )

    private val BLOCKED_KEYWORDS = listOf(
        "bkash", "nagad", "rocket", "upay", "cellfin", "nexuspay",
        "bank", "wallet", "authenticator", "bitwarden", "keepass", "1password"
    )

    fun isProtectedPackage(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        if (p.isEmpty()) return false
        if (p in BLOCKED_PACKAGES) return true
        val low = p.lowercase()
        return BLOCKED_KEYWORDS.any { low.contains(it) }
    }

    fun isSensitiveScreen(root: AccessibilityNodeInfo?): String? {
        if (root == null) return null
        val pkg = root.packageName?.toString().orEmpty()
        if (isProtectedPackage(pkg)) {
            return "Protected finance/security app ($pkg)"
        }
        if (hasVisiblePasswordField(root, 0)) {
            return "Password / PIN input detected"
        }
        return null
    }

    private fun hasVisiblePasswordField(node: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (node == null || depth > 26) return false
        if (node.isVisibleToUser && node.isPassword) return true
        val count = node.childCount
        for (i in 0 until count) {
            if (hasVisiblePasswordField(node.getChild(i), depth + 1)) return true
        }
        return false
    }
}
