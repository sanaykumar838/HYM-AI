package com.hym.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.math.abs

data class OcrLineItem(
    val text: String,
    val rect: Rect,
    val xPct: Int,
    val yPct: Int
)

object OcrEngine {

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private fun isCleanOcrText(s: String): Boolean {
        if (s.length < 2) return false
        var alnum = 0
        var weird = 0
        for (ch in s) {
            when {
                ch.isLetterOrDigit() -> alnum++
                ch == ' ' || ch in ".,-_'\"/():!?@#&+|" -> {}
                else -> weird++
            }
        }
        // Reject garbled Latin-OCR misreads of Bangla script or icons
        if (alnum < 2) return false
        if (weird > alnum) return false
        return (alnum.toFloat() / s.length) >= 0.45f
    }

    suspend fun recognizeScreen(service: AccessibilityService, maxHeight: Int = 1100): List<OcrLineItem> {
        val bmp = ScreenReader.captureScaledSoftwareBitmap(service, maxHeight = maxHeight) ?: return emptyList()
        val dm = service.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)
        val scaleX = sw.toFloat() / bmp.width.coerceAtLeast(1)
        val scaleY = sh.toFloat() / bmp.height.coerceAtLeast(1)

        return try {
            val image = InputImage.fromBitmap(bmp, 0)
            suspendCancellableCoroutine<List<OcrLineItem>> { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        val items = ArrayList<OcrLineItem>()
                        for (block in visionText.textBlocks) {
                            for (line in block.lines) {
                                val txt = line.text.replace(Regex("\\s+"), " ").trim()
                                val box = line.boundingBox ?: continue
                                if (!isCleanOcrText(txt)) continue
                                val realRect = Rect(
                                    (box.left * scaleX).toInt().coerceIn(0, sw),
                                    (box.top * scaleY).toInt().coerceIn(0, sh),
                                    (box.right * scaleX).toInt().coerceIn(1, sw),
                                    (box.bottom * scaleY).toInt().coerceIn(1, sh)
                                )
                                val xPct = ((realRect.centerX() * 100) / sw).coerceIn(0, 100)
                                val yPct = ((realRect.centerY() * 100) / sh).coerceIn(0, 100)
                                items.add(OcrLineItem(txt.take(72), realRect, xPct, yPct))
                            }
                        }
                        items.sortWith(compareBy<OcrLineItem>({ it.rect.top / 24 }, { it.rect.left }))
                        if (cont.isActive) cont.resume(items)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(emptyList())
                    }
            }
        } catch (e: Exception) {
            ConfigStore.log("[OCR] err: ${e.message}")
            emptyList()
        } finally {
            try {
                if (!bmp.isRecycled) bmp.recycle()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun enrichSnapshot(
        service: AccessibilityService,
        base: ScreenSnapshot,
        maxTotal: Int = 46
    ): ScreenSnapshot {
        if (base.privacyReason != null) return base
        val ocrItems = recognizeScreen(service)
        if (ocrItems.isEmpty()) return base

        val mergedMap = LinkedHashMap<Int, UiElement>(base.elements)
        val mergedLines = ArrayList<String>(base.lines)
        var nextId = (mergedMap.keys.maxOrNull() ?: 0) + 1
        var added = 0

        for (o in ocrItems) {
            if (mergedMap.size >= maxTotal) break
            if (o.yPct <= 4) continue
            val overlapsExisting = mergedMap.values.any { existing ->
                val sameLabel = existing.label.equals(o.text, ignoreCase = true) ||
                    existing.label.contains(o.text, ignoreCase = true)
                val nearPos = abs(existing.xPct - o.xPct) <= 8 && abs(existing.yPct - o.yPct) <= 4
                sameLabel && nearPos
            }
            if (overlapsExisting) continue

            val el = UiElement(
                id = nextId,
                kind = "OCR",
                label = o.text.take(58),
                resId = "",
                rect = o.rect,
                editable = false,
                focused = false,
                clickable = true,
                xPct = o.xPct,
                yPct = o.yPct
            )
            mergedMap[nextId] = el
            mergedLines.add("[$nextId]OCR@${o.xPct},${o.yPct} \"${el.label}\"")
            nextId++
            added++
        }

        if (added == 0) return base
        ConfigStore.log("[OCR] Enriched +$added offline elements (${base.activePackage})")
        val newSig = md5Short(base.activePackage + "|" + mergedLines.take(34).joinToString("\n"))
        return base.copy(lines = mergedLines, elements = mergedMap, signature = newSig)
    }

    private fun md5Short(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return bytes.take(5).joinToString("") { "%02x".format(it) }
    }
}
