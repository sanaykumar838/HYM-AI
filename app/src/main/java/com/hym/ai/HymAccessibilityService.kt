package com.hym.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.random.Random

class HymAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HymAccessibilityService? = null

        private val APP_ALIASES = mapOf(
            "whatsapp" to "com.whatsapp",
            "wa" to "com.whatsapp",
            "whatsapp business" to "com.whatsapp.w4b",
            "facebook" to "com.facebook.katana",
            "fb" to "com.facebook.katana",
            "fb lite" to "com.facebook.lite",
            "facebook lite" to "com.facebook.lite",
            "messenger" to "com.facebook.orca",
            "chrome" to "com.android.chrome",
            "youtube" to "com.google.android.youtube",
            "yt" to "com.google.android.youtube",
            "instagram" to "com.instagram.android",
            "ig" to "com.instagram.android",
            "telegram" to "org.telegram.messenger",
            "tg" to "org.telegram.messenger",
            "settings" to "com.android.settings",
            "gmail" to "com.google.android.gm",
            "google play store" to "com.android.vending",
            "play store" to "com.android.vending",
            "playstore" to "com.android.vending",
            "playstor" to "com.android.vending",
            "tiktok" to "com.zhiliaoapp.musically",
            "files" to "com.google.android.apps.nbu.files",
            "photos" to "com.google.android.apps.photos",
            "gallery" to "com.google.android.apps.photos",
            "contacts" to "com.google.android.contacts",
            "phone" to "com.google.android.dialer"
        )
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var hudView: View? = null
    private var hudStatusTv: TextView? = null
    private var hudPauseBtn: TextView? = null
    private var lastEventScanMs: Long = 0L
    var overlaySheet: OverlaySheet? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        overlaySheet = OverlaySheet(this)
        if (ConfigStore.isPillEnabled(this)) {
            overlaySheet?.showPill()
        }
        ConfigStore.log("HYM AI v4.0 Browser + X-Ray Engine CONNECTED.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        // Hard IPC throttle BEFORE touching rootInActiveWindow (saves 90% CPU/RAM on 4GB devices)
        if (now - lastEventScanMs < 1800L) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty() && pkg != "com.hym.ai" && pkg != "com.android.systemui") {
            lastEventScanMs = now
            val root = rootInActiveWindow
            if (root != null) {
                ScreenContextStore.recordIfSafe(root)
            }
        }
    }

    override fun onInterrupt() {
        AgentEngine.stop(this)
    }

    override fun onDestroy() {
        AgentEngine.stop(this)
        hideHud()
        overlaySheet?.destroyAll()
        overlaySheet = null
        instance = null
        super.onDestroy()
    }

    /**
     * Live Tap Ring X-Ray Marker: flashes a glowing non-touchable ring at the exact (x, y)
     * before dispatching a tap so the user can visually verify agent precision!
     */
    fun showTapRing(x: Float, y: Float) {
        uiHandler.post {
            try {
                val manager = wm ?: return@post
                val density = resources.displayMetrics.density
                val sizePx = (44f * density).toInt()
                val ring = View(this).apply {
                    setBackgroundResource(R.drawable.bg_tap_ring)
                }
                val params = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    this.x = (x - sizePx / 2f).toInt().coerceAtLeast(0)
                    this.y = (y - sizePx / 2f).toInt().coerceAtLeast(0)
                }
                manager.addView(ring, params)
                uiHandler.postDelayed({
                    try { manager.removeView(ring) } catch (_: Exception) {}
                }, 380L)
            } catch (_: Exception) {
            }
        }
    }

    fun showHud(status: String, paused: Boolean = AgentEngine.isPaused) {
        uiHandler.post {
            try {
                if (hudView == null) {
                    val v = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = 66
                    }

                    v.findViewById<TextView>(R.id.hudStopBtn).setOnClickListener {
                        AgentEngine.stop(this)
                    }
                    val pBtn = v.findViewById<TextView>(R.id.hudPauseBtn)
                    pBtn.setOnClickListener {
                        AgentEngine.togglePause(this)
                    }

                    var initX = 0
                    var initY = 0
                    var downX = 0f
                    var downY = 0f
                    v.setOnTouchListener { _, ev ->
                        when (ev.action) {
                            MotionEvent.ACTION_DOWN -> {
                                initX = params.x
                                initY = params.y
                                downX = ev.rawX
                                downY = ev.rawY
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                params.x = initX + (ev.rawX - downX).toInt()
                                params.y = initY + (ev.rawY - downY).toInt()
                                wm?.updateViewLayout(v, params)
                                true
                            }
                            else -> false
                        }
                    }

                    wm?.addView(v, params)
                    hudView = v
                    hudStatusTv = v.findViewById(R.id.hudStatus)
                    hudPauseBtn = pBtn
                }
                hudStatusTv?.text = status
                hudPauseBtn?.text = if (paused) "RESUME" else "PAUSE"
            } catch (_: Exception) {
            }
        }
    }

    fun hideHud() {
        uiHandler.post {
            val v = hudView ?: return@post
            try {
                wm?.removeView(v)
            } catch (_: Exception) {
            }
            hudView = null
            hudStatusTv = null
            hudPauseBtn = null
        }
    }

    suspend fun setClipboardSafe(text: String) = withContext(Dispatchers.Main) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("hym_ai", text))
        } catch (_: Exception) {
        }
    }

    suspend fun readClipboardSafe(): String = withContext(Dispatchers.Main) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this@HymAccessibilityService)?.toString()?.trim()?.take(200).orEmpty()
            } else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun clickElementSmart(el: UiElement): String {
        showTapRing(el.rect.centerX().toFloat(), el.rect.centerY().toFloat())
        val root = ScreenReader.findTargetRoot(this)
        if (root != null) {
            val matched = findMatchingNode(root, el)
            if (matched != null) {
                val clickTarget = findClickableAncestor(matched, el.rect)
                if (clickTarget != null && clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return "node_click"
                }
            }
        }
        tapHuman(el.rect)
        return "gesture_tap"
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, target: UiElement): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 35) return
            if (n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val cxDiff = abs(r.centerX() - target.rect.centerX())
                val cyDiff = abs(r.centerY() - target.rect.centerY())
                if (cxDiff <= 45 && cyDiff <= 45 && Rect.intersects(r, target.rect)) {
                    var score = 120 - (cxDiff + cyDiff)
                    val rid = n.viewIdResourceName?.substringAfterLast('/') ?: ""
                    if (target.resId.isNotEmpty() && rid == target.resId) score += 60
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    if (target.label.isNotEmpty() && (txt == target.label || desc == target.label)) score += 50
                    if (n.isClickable) score += 25
                    if (score > bestScore) {
                        bestScore = score
                        best = n
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo, origRect: Rect): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops <= 3) {
            if (cur.isClickable) {
                val r = Rect()
                cur.getBoundsInScreen(r)
                val reasonableSize = r.width() <= (origRect.width() * 1.6f + 120) &&
                    r.height() <= (origRect.height() * 1.6f + 120)
                if (reasonableSize) return cur
            }
            cur = cur.parent
            hops++
        }
        return null
    }

    fun tapHuman(rect: Rect) {
        val dx = (rect.width() / 4).coerceIn(0, 6)
        val dy = (rect.height() / 4).coerceIn(0, 4)
        val x = (rect.centerX() + if (dx > 0) Random.nextInt(-dx, dx + 1) else 0).coerceAtLeast(1).toFloat()
        val y = (rect.centerY() + if (dy > 0) Random.nextInt(-dy, dy + 1) else 0).coerceAtLeast(1).toFloat()
        showTapRing(x, y)
        dispatchTouch(x, y, Random.nextLong(50L, 90L))
    }

    fun tapNorm(nx: Int, ny: Int) {
        val dm = resources.displayMetrics
        val x = (nx.coerceIn(1, 999) * dm.widthPixels / 1000f + Random.nextInt(-4, 5)).coerceAtLeast(1f)
        val y = (ny.coerceIn(1, 999) * dm.heightPixels / 1000f + Random.nextInt(-4, 5)).coerceAtLeast(1f)
        showTapRing(x, y)
        dispatchTouch(x, y, Random.nextLong(50L, 90L))
    }

    fun tapAbsolute(x: Float, y: Float) {
        val dm = resources.displayMetrics
        val safeX = x.coerceIn(2f, (dm.widthPixels - 2).toFloat())
        val safeY = y.coerceIn(2f, (dm.heightPixels - 2).toFloat())
        showTapRing(safeX, safeY)
        dispatchTouch(safeX, safeY, Random.nextLong(50L, 95L))
    }

    private fun dispatchTouch(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    fun swipeHuman(nx1: Int, ny1: Int, nx2: Int, ny2: Int) {
        val dm = resources.displayMetrics
        val x1 = (nx1 * dm.widthPixels / 1000f + Random.nextInt(-10, 11)).coerceIn(5f, dm.widthPixels - 5f)
        val y1 = (ny1 * dm.heightPixels / 1000f + Random.nextInt(-10, 11)).coerceIn(5f, dm.heightPixels - 5f)
        val x2 = (nx2 * dm.widthPixels / 1000f + Random.nextInt(-10, 11)).coerceIn(5f, dm.widthPixels - 5f)
        val y2 = (ny2 * dm.heightPixels / 1000f + Random.nextInt(-10, 11)).coerceIn(5f, dm.heightPixels - 5f)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val dur = Random.nextLong(250L, 380L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, dur))
            .build()
        dispatchGesture(gesture, null, null)
    }

    suspend fun inputTextSmart(targetEl: UiElement?, text: String, submitSearch: Boolean): String {
        if (targetEl != null) {
            clickElementSmart(targetEl)
            delay(400)
        }
        val root = ScreenReader.findTargetRoot(this) ?: return "Input failed: no active window."
        if (PrivacyShield.isSensitiveScreen(root) != null) return "Blocked by Privacy Shield."
        val node = findInputNode(root, targetEl?.rect) ?: return "No editable field found."
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typed = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            setClipboardSafe(text)
            delay(120)
            typed = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        if (!typed) return "Could not type into field."

        if (submitSearch) {
            delay(280)
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            return if (submitted) {
                "Typed '$text' + IME_ENTER."
            } else {
                "Typed '$text', IME_ENTER skipped; tap suggestion/search icon."
            }
        }
        return "Typed '$text'."
    }

    suspend fun pasteIntoField(targetEl: UiElement?): String {
        if (targetEl != null) {
            clickElementSmart(targetEl)
            delay(380)
        }
        val root = ScreenReader.findTargetRoot(this) ?: return "No window."
        val node = findInputNode(root, targetEl?.rect) ?: return "No input box."
        if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return "Pasted."
        val clip = readClipboardSafe()
        if (clip.isNotBlank()) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clip)
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "Set text from clipboard."
        }
        return "Paste failed."
    }

    fun findInputNode(root: AccessibilityNodeInfo, targetRect: Rect?): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && !focused.isPassword) return focused

        var bestMatch: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || bestMatch != null) return
            val isEdit = n.isEditable || (n.className?.toString()?.contains("EditText") == true)
            if (isEdit && n.isVisibleToUser && !n.isPassword) {
                if (targetRect == null) {
                    bestMatch = n
                    return
                }
                val r = Rect()
                n.getBoundsInScreen(r)
                if (Rect.intersects(r, targetRect)) {
                    bestMatch = n
                    return
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return bestMatch ?: focused
    }

    fun openApp(query: String): String {
        val key = query.trim().lowercase()
        val directPkg = APP_ALIASES[key] ?: if (key.contains(".") && !key.contains(" ")) key else null
        var pkg = directPkg
        if (pkg == null) {
            val pm = packageManager
            val apps = pm.getInstalledApplications(0)
            for (info in apps) {
                val label = pm.getApplicationLabel(info).toString().lowercase()
                if (label == key || label.contains(key) || info.packageName.lowercase().contains(key.replace(" ", ""))) {
                    if (pm.getLaunchIntentForPackage(info.packageName) != null) {
                        pkg = info.packageName
                        break
                    }
                }
            }
        }
        val intent = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
        return if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            "Launched $pkg"
        } else {
            ConfigStore.log("App not found: $query")
            "App '$query' not found."
        }
    }

    fun openUrl(url: String): String {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "Opened URL"
        } catch (e: Exception) {
            ConfigStore.log("URL error: ${e.message}")
            "URL error: ${e.message}"
        }
    }

    fun pressBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun pressHome() {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }
}
