package com.hym.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.coroutines.resume

data class UiElement(
    val id: Int,
    val kind: String,
    val label: String,
    val resId: String,
    val rect: Rect,
    val editable: Boolean,
    val focused: Boolean,
    val clickable: Boolean,
    val xPct: Int,
    val yPct: Int
)

data class ScreenSnapshot(
    val lines: List<String>,
    val elements: Map<Int, UiElement>,
    val signature: String,
    val activePackage: String,
    val privacyReason: String? = null
)

object ScreenReader {

    @Volatile
    private var lastShotMs: Long = 0L

    private val IGNORED_PACKAGES = setOf(
        "com.hym.ai",
        "com.android.systemui",
        "com.google.android.inputmethod.latin",
        "com.ridmik.ime",
        "com.miui.securitycenter"
    )

    fun captureUi(service: AccessibilityService, maxElements: Int = 42): ScreenSnapshot {
        val root = findTargetRoot(service)
            ?: return ScreenSnapshot(emptyList(), emptyMap(), "empty", "unknown")

        val shieldReason = PrivacyShield.isSensitiveScreen(root)
        if (shieldReason != null) {
            val pkg = root.packageName?.toString() ?: "protected"
            return ScreenSnapshot(emptyList(), emptyMap(), "shield_$pkg", pkg, privacyReason = shieldReason)
        }

        val dm = service.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)

        val pkgCounts = HashMap<String, Int>()
        val rawItems = ArrayList<UiElement>()
        val seen = HashSet<String>()

        fun collectChildTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
            if (depth > 5 || out.size >= 4) return
            val count = node.childCount
            for (i in 0 until count) {
                val c = node.getChild(i) ?: continue
                if (!c.isVisibleToUser || c.isPassword) continue
                val cls = c.className?.toString()?.substringAfterLast('.') ?: ""
                if (c.isClickable || c.isEditable || cls.contains("EditText")) continue
                val t = c.text?.toString()?.trim().orEmpty()
                val d = c.contentDescription?.toString()?.trim().orEmpty()
                val piece = if (t.isNotEmpty()) t else d
                if (piece.isNotEmpty() && !out.contains(piece)) {
                    out.add(piece)
                }
                collectChildTexts(c, out, depth + 1)
            }
        }

        fun walk(node: AccessibilityNodeInfo?, depth: Int, insideMergedClickable: Boolean) {
            if (node == null || depth > 34 || rawItems.size > 220) return
            val pkg = node.packageName?.toString().orEmpty()
            if (pkg.isNotEmpty() && pkg !in IGNORED_PACKAGES) {
                pkgCounts[pkg] = (pkgCounts[pkg] ?: 0) + 1
            }
            if (!node.isVisibleToUser || node.isPassword) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val onScreen = rect.width() > 2 && rect.height() > 2 &&
                rect.bottom > 0 && rect.top < sh && rect.right > 0 && rect.left < sw

            val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
            val rid = node.viewIdResourceName?.substringAfterLast('/') ?: ""
            val editable = node.isEditable || cls.contains("EditText") || cls.contains("AutoComplete")
            val clickable = node.isClickable
            val focused = node.isFocused
            val isHugeContainer = rect.width() > (sw * 0.96f) && rect.height() > (sh * 0.85f)

            var mergedHere = false
            if (onScreen && !isHugeContainer) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val hint = node.hintText?.toString()?.trim().orEmpty()
                var label = when {
                    txt.isNotEmpty() -> txt
                    desc.isNotEmpty() -> desc
                    hint.isNotEmpty() -> hint
                    else -> ""
                }

                if (clickable && !editable && label.isEmpty()) {
                    val parts = ArrayList<String>()
                    collectChildTexts(node, parts, 0)
                    if (parts.isNotEmpty()) {
                        label = parts.joinToString(" | ")
                        mergedHere = true
                    }
                }

                val shouldEmit = when {
                    editable || focused -> true
                    clickable -> label.isNotEmpty() || rid.isNotEmpty()
                    !insideMergedClickable && label.length in 2..60 -> true
                    else -> false
                }

                if (shouldEmit) {
                    val xPct = ((rect.centerX() * 100) / sw).coerceIn(0, 100)
                    val yPct = ((rect.centerY() * 100) / sh).coerceIn(0, 100)
                    val dedupKey = "${xPct / 2}:${yPct / 2}:${label.take(24)}:${rid.take(16)}"
                    if (seen.add(dedupKey)) {
                        val kind = when {
                            editable -> "IN"
                            clickable -> "B"
                            else -> "T"
                        }
                        val cleanLabel = label.replace(Regex("\\s+"), " ").take(58)
                        rawItems.add(
                            UiElement(
                                id = 0,
                                kind = kind,
                                label = cleanLabel,
                                resId = rid.take(24),
                                rect = rect,
                                editable = editable,
                                focused = focused,
                                clickable = clickable,
                                xPct = xPct,
                                yPct = yPct
                            )
                        )
                    }
                }
            }

            val nextInside = insideMergedClickable || mergedHere
            val count = node.childCount
            for (i in 0 until count) {
                walk(node.getChild(i), depth + 1, nextInside)
            }
        }

        walk(root, 0, false)
        rawItems.sortWith(compareBy<UiElement>({ it.rect.top / 24 }, { it.rect.left }))

        val selected = if (rawItems.size > maxElements) {
            val priority = rawItems.filter { it.editable || it.focused || it.yPct <= 16 || it.yPct >= 88 }
            val midButtons = rawItems.filter { !priority.contains(it) && (it.kind == "B" || it.kind == "IN") }
            val midText = rawItems.filter { !priority.contains(it) && it.kind == "T" }
            val combined = ArrayList<UiElement>(maxElements)
            combined.addAll(priority.take((maxElements * 0.45f).toInt()))
            val rem1 = (maxElements - combined.size).coerceAtLeast(0)
            combined.addAll(midButtons.take(rem1))
            val rem2 = (maxElements - combined.size).coerceAtLeast(0)
            if (rem2 > 0) combined.addAll(midText.take(rem2))
            combined.sortWith(compareBy<UiElement>({ it.rect.top / 24 }, { it.rect.left }))
            combined
        } else {
            rawItems
        }

        val lines = ArrayList<String>(selected.size)
        val map = LinkedHashMap<Int, UiElement>(selected.size)
        selected.forEachIndexed { idx, el ->
            val num = idx + 1
            val indexed = el.copy(id = num)
            val tag = when {
                el.label.isNotEmpty() && el.resId.isNotEmpty() && (el.kind == "B" || el.kind == "IN") ->
                    "\"${el.label}\" #${el.resId}"
                el.label.isNotEmpty() -> "\"${el.label}\""
                else -> "#${el.resId.ifEmpty { el.kind }}"
            }
            val focusFlag = if (el.focused) " *" else ""
            lines.add("[$num]${el.kind}@${el.xPct},${el.yPct} $tag$focusFlag")
            map[num] = indexed
        }

        val activePkg = pkgCounts.maxByOrNull { it.value }?.key ?: root.packageName?.toString() ?: "unknown"
        val sig = md5Short(activePkg + "|" + lines.take(30).joinToString("\n"))
        return ScreenSnapshot(lines, map, sig, activePkg)
    }

    /**
     * Strictly resolves the foreground APPLICATION window, ignoring soft keyboards (IME),
     * HYM AI overlays, and SystemUI notifications!
     */
    fun findTargetRoot(service: AccessibilityService): AccessibilityNodeInfo? {
        val windows = service.windows
        if (windows != null && windows.isNotEmpty()) {
            var fallbackApp: AccessibilityNodeInfo? = null
            for (win in windows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = win.root ?: continue
                val pkg = r.packageName?.toString().orEmpty()
                if (pkg.isEmpty() || pkg in IGNORED_PACKAGES) continue
                if (win.isActive || win.isFocused) return r
                if (fallbackApp == null) fallbackApp = r
            }
            if (fallbackApp != null) return fallbackApp
        }
        val active = service.rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        return if (activePkg !in IGNORED_PACKAGES) active else active
    }

    suspend fun captureScaledSoftwareBitmap(service: AccessibilityService, maxHeight: Int = 720): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val root = findTargetRoot(service)
        if (PrivacyShield.isSensitiveScreen(root) != null) return null

        val elapsed = System.currentTimeMillis() - lastShotMs
        if (elapsed < 1200L) {
            delay(1200L - elapsed)
        }
        lastShotMs = System.currentTimeMillis()

        return suspendCancellableCoroutine { cont ->
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    ContextCompat.getMainExecutor(service),
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                                if (hwBmp == null) {
                                    if (cont.isActive) cont.resume(null)
                                    return
                                }
                                val softBmp: Bitmap? = hwBmp.copy(Bitmap.Config.ARGB_8888, true)
                                hwBmp.recycle()
                                if (softBmp == null) {
                                    if (cont.isActive) cont.resume(null)
                                    return
                                }
                                val finalBmp = if (softBmp.height > maxHeight) {
                                    val nw = (softBmp.width * (maxHeight.toFloat() / softBmp.height)).toInt().coerceAtLeast(1)
                                    val scaled = Bitmap.createScaledBitmap(softBmp, nw, maxHeight, true)
                                    softBmp.recycle()
                                    if (scaled.isMutable) scaled else scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }
                                } else {
                                    softBmp
                                }
                                if (cont.isActive) cont.resume(finalBmp)
                            } catch (_: Exception) {
                                if (cont.isActive) cont.resume(null)
                            } finally {
                                try { hb.close() } catch (_: Exception) {}
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun md5Short(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return bytes.take(5).joinToString("") { "%02x".format(it) }
    }
}
