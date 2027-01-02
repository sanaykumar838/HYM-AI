package com.hym.ai

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

object AppPlaybooks {

    private val CANVAS_PACKAGES = setOf(
        "com.facebook.lite",
        "com.instagram.android",
        "com.zhiliaoapp.musically"
    )

    fun isSparseCanvasApp(pkg: String): Boolean = pkg in CANVAS_PACKAGES

    fun openDeepLink(ctx: Context, rawTarget: String): String {
        val target = rawTarget.trim()
        val key = target.lowercase()
        val pm = ctx.packageManager

        return try {
            when (key) {
                "fb_groups", "facebook_groups" -> {
                    when {
                        tryViewUri(ctx, "fb://groups", "com.facebook.katana") -> "Opened Facebook Groups (deep link)"
                        tryViewUri(ctx, "fb://groups", "com.facebook.lite") -> "Opened FB Lite Groups (deep link)"
                        isInstalled(pm, "com.facebook.lite") -> {
                            launchPackage(ctx, "com.facebook.lite")
                            "Opened FB Lite (tap top-right Menu ≡ -> Groups -> Your groups)"
                        }
                        else -> {
                            tryViewUri(ctx, "https://m.facebook.com/groups", null)
                            "Opened Mobile Facebook Groups in browser"
                        }
                    }
                }
                "fb_lite_groups" -> {
                    when {
                        tryViewUri(ctx, "fb://groups", "com.facebook.lite") -> "Opened FB Lite Groups (deep link)"
                        isInstalled(pm, "com.facebook.lite") -> {
                            launchPackage(ctx, "com.facebook.lite")
                            "Opened FB Lite (tap top-right Menu ≡ -> Groups -> Your groups)"
                        }
                        else -> {
                            tryViewUri(ctx, "https://m.facebook.com/groups", null)
                            "Opened Mobile Facebook Groups"
                        }
                    }
                }
                "fb_web_groups" -> {
                    tryViewUri(ctx, "https://m.facebook.com/groups", null)
                    "Opened m.facebook.com/groups"
                }
                "fb_notifications" -> {
                    if (tryViewUri(ctx, "fb://notifications", null)) "Opened FB Notifications" else "Could not open FB Notifications"
                }
                "yt_home" -> {
                    if (tryViewUri(ctx, "https://www.youtube.com", "com.google.android.youtube")) "Opened YouTube" else "Opened YouTube web"
                }
                "android_wifi" -> {
                    ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Opened Wi-Fi Settings"
                }
                "android_bluetooth" -> {
                    ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Opened Bluetooth Settings"
                }
                "android_apps" -> {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Opened App Settings"
                }
                else -> {
                    if (target.contains("://")) {
                        if (tryViewUri(ctx, target, null)) "Opened link: $target" else "Failed to open URI: $target"
                    } else {
                        "Unknown deep link '$target'"
                    }
                }
            }
        } catch (e: Exception) {
            "Deep link err: ${e.message}"
        }
    }

    fun getPlaybookHint(goal: String, activePkg: String): String {
        val g = goal.lowercase()
        val hints = ArrayList<String>()

        if (activePkg == "com.facebook.lite" || g.contains("fb lite") || g.contains("facebook lite")) {
            hints.add("FB Lite Playbook: Top-right ≡ menu icon is near @91,9 (use need_vision if not in UI). Inside Menu -> tap 'Groups' -> tap 'Your groups' / 'See all'. Once on the groups list, call action 'scroll_and_collect' with sort_az:true instead of manually scrolling!")
        } else if (activePkg == "com.facebook.katana" || g.contains("facebook") || g.contains("fb ")) {
            hints.add("Facebook Playbook: You can call open_deep_link('fb_groups') to jump to Groups, or tap ≡ Menu -> Groups -> Your groups. Once on a long list, call 'scroll_and_collect'!")
        }

        if (g.contains("whatsapp") || g.contains("wa ") || activePkg.startsWith("com.whatsapp")) {
            hints.add("WhatsApp Playbook: Prefer calling native action 'send_whatsapp' directly (supports @key from NOTES) instead of opening WhatsApp manually!")
        }

        if (activePkg == "com.instagram.android" || g.contains("instagram")) {
            hints.add("Instagram Playbook: Bottom bar icons are Home(@10,96), Search(@30,96), Post(@50,96), Reels(@70,96), Profile(@90,96).")
        }

        if (activePkg == "org.telegram.messenger" || g.contains("telegram")) {
            hints.add("Telegram Playbook: Top-right Search icon finds chats/channels -> tap result -> type -> tap Send button.")
        }

        return hints.take(2).joinToString(" | ")
    }

    private fun tryViewUri(ctx: Context, uriStr: String, pkg: String?): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg != null) setPackage(pkg)
            }
            if (pkg != null && intent.resolveActivity(ctx.packageManager) == null) {
                return false
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun launchPackage(ctx: Context, pkg: String) {
        ctx.packageManager.getLaunchIntentForPackage(pkg)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(it)
        }
    }

    private fun isInstalled(pm: PackageManager, pkg: String): Boolean {
        return try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }
}
