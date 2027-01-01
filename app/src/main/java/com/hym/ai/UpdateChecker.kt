package com.hym.ai

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class OtaRelease(
    val tag: String,
    val apkUrl: String,
    val sizeMb: String
)

object UpdateChecker {
    private const val LATEST_API = "https://api.github.com/repos/sanaykumar838/HYM-AI/releases/latest"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun checkLatest(ctx: Context): OtaRelease? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(LATEST_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HYM-AI-Updater")
                .get()
                .build()

            val body = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string().orEmpty()
            }
            if (body.isBlank()) return@withContext null

            val root = JSONObject(body)
            val tag = root.optString("tag_name").trim()
            if (tag.isEmpty()) return@withContext null

            val assets = root.optJSONArray("assets") ?: return@withContext null
            var apkUrl = ""
            var sizeBytes = 0L
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url")
                    sizeBytes = a.optLong("size", 0L)
                    break
                }
            }
            if (apkUrl.isEmpty()) return@withContext null

            if (isNewerThanInstalled(ctx, tag)) {
                val mb = if (sizeBytes > 0) "%.1f MB".format(sizeBytes / (1024.0 * 1024.0)) else "APK"
                OtaRelease(tag, apkUrl, mb)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isNewerThanInstalled(ctx: Context, remoteTag: String): Boolean {
        return try {
            val pInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val currentVer = pInfo.versionName.orEmpty()
            val curCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode
            }

            // Tag format: v2.2.0-b12
            val remoteVer = remoteTag.removePrefix("v").substringBefore("-b").trim()
            val remoteBuild = remoteTag.substringAfter("-b", "").toIntOrNull() ?: 0

            val cmp = compareSemver(remoteVer, currentVer)
            if (cmp != 0) return cmp > 0
            // Same semantic version: check if remote build number is ahead of stored last-installed build
            val prefs = ctx.getSharedPreferences("hym_ota_prefs", Context.MODE_PRIVATE)
            val lastSeenBuild = prefs.getInt("installed_build_$currentVer", 0)
            remoteBuild > maxOf(lastSeenBuild, curCode)
        } catch (_: Exception) {
            false
        }
    }

    fun markBuildTriggered(ctx: Context, tag: String) {
        val ver = tag.removePrefix("v").substringBefore("-b").trim()
        val build = tag.substringAfter("-b", "").toIntOrNull() ?: return
        ctx.getSharedPreferences("hym_ota_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("installed_build_$ver", build)
            .apply()
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = a.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    suspend fun downloadAndInstall(
        ctx: Context,
        release: OtaRelease,
        onProgress: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
                withContext(Dispatchers.Main) {
                    val i = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:${ctx.packageName}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    ctx.startActivity(i)
                }
                return@withContext false
            }

            withContext(Dispatchers.Main) { onProgress("DOWNLOADING ${release.tag}...") }
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(dir, "HYM-AI-update.apk")
            if (outFile.exists()) outFile.delete()

            val req = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "HYM-AI-Updater")
                .get()
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val body = resp.body ?: return@withContext false
                val total = body.contentLength()
                var readSum = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                            readSum += n
                            if (total > 0) {
                                val pct = ((readSum * 100) / total).toInt()
                                if (pct != lastPct && pct % 10 == 0) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) {
                                        onProgress("DOWNLOADING ${release.tag}... $pct%")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            markBuildTriggered(ctx, release.tag)
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                onProgress("INSTALLING ${release.tag}...")
                ctx.startActivity(installIntent)
            }
            true
        } catch (e: Exception) {
            ConfigStore.log("OTA error: ${e.message}")
            false
        }
    }
}
