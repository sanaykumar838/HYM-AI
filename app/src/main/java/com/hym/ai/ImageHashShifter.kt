package com.hym.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import java.io.FileOutputStream
import kotlin.random.Random

object ImageHashShifter {

    /**
     * Generates a visually identical JPEG copy with tiny corner pixel variation & random JPEG quality (88..95)
     * so every Facebook group receives a completely unique file hash (MD5/SHA256) to prevent duplicate-image spam flags.
     */
    fun createUniqueVariant(ctx: Context, sourcePath: String): File? {
        if (sourcePath.isBlank()) return null
        val srcFile = File(sourcePath)
        if (!srcFile.exists()) return null

        return try {
            val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(sourcePath, optsBounds)
            val maxDim = 1280
            var sample = 1
            while ((optsBounds.outWidth / sample) > maxDim * 2 || (optsBounds.outHeight / sample) > maxDim * 2) {
                sample *= 2
            }

            val optsDec = BitmapFactory.Options().apply {
                inSampleSize = sample
                inMutable = true
            }
            val rawBmp = BitmapFactory.decodeFile(sourcePath, optsDec) ?: return null
            val bmp = if (rawBmp.isMutable) rawBmp else rawBmp.copy(Bitmap.Config.ARGB_8888, true).also { rawBmp.recycle() }

            // Subtle invisible corner pixel jitter
            val w = bmp.width
            val h = bmp.height
            if (w > 4 && h > 4) {
                val px = bmp.getPixel(w - 2, h - 2)
                val r = (Color.red(px) + Random.nextInt(-3, 4)).coerceIn(0, 255)
                val g = (Color.green(px) + Random.nextInt(-3, 4)).coerceIn(0, 255)
                val b = (Color.blue(px) + Random.nextInt(-3, 4)).coerceIn(0, 255)
                bmp.setPixel(w - 2, h - 2, Color.rgb(r, g, b))
            }

            val dir = File(ctx.cacheDir, "fb_posts").apply { mkdirs() }
            // Keep cache clean
            dir.listFiles()?.forEach { old ->
                if (System.currentTimeMillis() - old.lastModified() > 3600_000L) old.delete()
            }

            val outFile = File(dir, "post_${System.currentTimeMillis()}_${Random.nextInt(100, 999)}.jpg")
            val quality = Random.nextInt(88, 96)
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos)
            }
            bmp.recycle()
            outFile
        } catch (e: Exception) {
            ConfigStore.log("[IMG_SHIFT] err: ${e.message}")
            null
        }
    }
}
