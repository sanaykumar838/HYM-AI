package com.hym.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Base64
import java.io.ByteArrayOutputStream

data class SomFrame(
    val jpegB64: String,
    val markRects: Map<Int, Rect>,
    val markLegend: String
)

object SomVision {

    suspend fun captureAnnotatedFrame(
        service: AccessibilityService,
        snapshot: ScreenSnapshot
    ): SomFrame? {
        val bmp = ScreenReader.captureScaledSoftwareBitmap(service, maxHeight = 720) ?: return null
        return try {
            val dm = service.resources.displayMetrics
            val sw = dm.widthPixels.coerceAtLeast(1).toFloat()
            val sh = dm.heightPixels.coerceAtLeast(1).toFloat()
            val scaleX = bmp.width / sw
            val scaleY = bmp.height / sh

            val marks = LinkedHashMap<Int, Rect>()
            val legend = StringBuilder()

            // Prefer clickable/editable UI nodes first (up to 28 clean marks)
            val targets = snapshot.elements.values
                .filter { it.clickable || it.editable || it.kind == "B" || it.kind == "IN" }
                .take(28)

            if (targets.size >= 4) {
                var idx = 1
                for (el in targets) {
                    marks[idx] = el.rect
                    val lbl = el.label.ifBlank { el.resId.ifBlank { el.kind } }.take(22)
                    legend.append("[$idx]=$lbl ")
                    idx++
                }
            } else {
                // Sparse Canvas app (e.g. FB Lite / custom OpenGL/Flutter view): overlay 3x6 smart grid marks
                val cols = 3
                val rows = 6
                val cellW = (sw / cols).toInt()
                val cellH = ((sh * 0.84f) / rows).toInt()
                val topOffset = (sh * 0.08f).toInt()
                var idx = 1
                for (r in 0 until rows) {
                    for (c in 0 until cols) {
                        val left = c * cellW + 10
                        val top = topOffset + r * cellH + 10
                        val rect = Rect(left, top, (c + 1) * cellW - 10, topOffset + (r + 1) * cellH - 10)
                        marks[idx] = rect
                        idx++
                    }
                }
                legend.append("Grid marks [1..18] cover screen zones.")
            }

            drawMarksOnBitmap(bmp, marks, scaleX, scaleY)

            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 64, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            SomFrame(b64, marks, legend.toString().trim())
        } finally {
            bmp.recycle()
        }
    }

    private fun drawMarksOnBitmap(
        bmp: Bitmap,
        marks: Map<Int, Rect>,
        scaleX: Float,
        scaleY: Float
    ) {
        val canvas = Canvas(bmp)
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(210, 0, 232, 255)
            strokeWidth = 2.2f
        }
        val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(230, 10, 18, 36)
        }
        val tagBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(245, 45, 255, 172)
            strokeWidth = 1.6f
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        for ((id, rawRect) in marks) {
            val l = (rawRect.left * scaleX).coerceIn(2f, bmp.width - 6f)
            val t = (rawRect.top * scaleY).coerceIn(2f, bmp.height - 6f)
            val r = (rawRect.right * scaleX).coerceIn(l + 4f, bmp.width - 2f)
            val b = (rawRect.bottom * scaleY).coerceIn(t + 4f, bmp.height - 2f)

            canvas.drawRoundRect(RectF(l, t, r, b), 6f, 6f, boxPaint)

            val label = id.toString()
            val badgeW = if (id >= 10) 30f else 24f
            val badgeH = 22f
            val bx = l.coerceIn(2f, bmp.width - badgeW - 2f)
            val by = t.coerceIn(2f, bmp.height - badgeH - 2f)
            val badgeRect = RectF(bx, by, bx + badgeW, by + badgeH)

            canvas.drawRoundRect(badgeRect, 6f, 6f, tagBg)
            canvas.drawRoundRect(badgeRect, 6f, 6f, tagBorder)
            canvas.drawText(label, badgeRect.centerX(), badgeRect.centerY() + 6f, textPaint)
        }
    }
}
