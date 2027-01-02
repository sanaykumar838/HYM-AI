package com.hym.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

object ChatImageHelper {

    private val thumbCache = object : LruCache<String, Bitmap>(16) {}

    fun saveScaledImageFromUri(ctx: Context, uri: Uri, maxDim: Int = 1024): String? {
        return try {
            val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsBounds) }
            val rawW = optsBounds.outWidth
            val rawH = optsBounds.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var sample = 1
            while ((rawW / sample) > maxDim * 2 || (rawH / sample) > maxDim * 2) {
                sample *= 2
            }

            val optsDecode = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, optsDecode)
            } ?: return null

            val scale = minOf(maxDim.toFloat() / decoded.width, maxDim.toFloat() / decoded.height, 1f)
            val finalBmp = if (scale < 0.99f) {
                val nw = (decoded.width * scale).toInt().coerceAtLeast(1)
                val nh = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, nw, nh, true).also { decoded.recycle() }
            } else {
                decoded
            }

            val dir = File(ctx.filesDir, "chat_imgs").apply { mkdirs() }
            val outFile = File(dir, "img_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 78, fos)
            }
            finalBmp.recycle()
            outFile.absolutePath
        } catch (e: Exception) {
            ConfigStore.log("Image attach err: ${e.message}")
            null
        }
    }

    fun loadThumbnail(path: String, reqSize: Int = 360): Bitmap? {
        if (path.isBlank()) return null
        thumbCache.get(path)?.let { if (!it.isRecycled) return it }
        val f = File(path)
        if (!f.exists()) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var sample = 1
            while ((opts.outWidth / sample) > reqSize * 2 || (opts.outHeight / sample) > reqSize * 2) {
                sample *= 2
            }
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(path, decOpts)
            if (bmp != null) thumbCache.put(path, bmp)
            bmp
        } catch (_: Exception) {
            null
        }
    }

    fun encodeFileToBase64(path: String): String? {
        if (path.isBlank()) return null
        val f = File(path)
        if (!f.exists()) return null
        return try {
            val bytes = f.readBytes()
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }
}
