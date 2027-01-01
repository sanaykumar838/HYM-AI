package com.hym.ai

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

class OverlaySheet(private val service: HymAccessibilityService) {

    private val uiHandler = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var pillView: View? = null
    private var sheetView: View? = null
    private var pendingPlanMsg: ChatMessage? = null

    fun isPillShowing(): Boolean = pillView != null
    fun isSheetShowing(): Boolean = sheetView != null

    fun showPill() {
        uiHandler.post {
            if (pillView != null) return@post
            try {
                val v = LayoutInflater.from(service).inflate(R.layout.overlay_floating_pill, null)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    x = 12
                    y = 80
                }

                var initX = 0
                var initY = 0
                var downX = 0f
                var downY = 0f
                var moved = false

                v.setOnTouchListener { _, ev ->
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            initX = params.x
                            initY = params.y
                            downX = ev.rawX
                            downY = ev.rawY
                            moved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (downX - ev.rawX).toInt()
                            val dy = (ev.rawY - downY).toInt()
                            if (abs(dx) > 10 || abs(dy) > 10) moved = true
                            params.x = (initX + dx).coerceAtLeast(0)
                            params.y = initY + dy
                            wm.updateViewLayout(v, params)
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!moved) {
                                openSheet()
                            }
                            true
                        }
                        else -> false
                    }
                }

                wm.addView(v, params)
                pillView = v
                ConfigStore.setPillEnabled(service, true)
            } catch (e: Exception) {
                ConfigStore.log("Pill overlay err: ${e.message}")
            }
        }
    }

    fun hidePill() {
        uiHandler.post {
            closeSheetInternal()
            val v = pillView ?: return@post
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
            pillView = null
            ConfigStore.setPillEnabled(service, false)
        }
    }

    fun openSheet() {
        uiHandler.post {
            if (sheetView != null) return@post
            try {
                pillView?.visibility = View.GONE
                val v = LayoutInflater.from(service).inflate(R.layout.overlay_glass_sheet, null)
                val dm = service.resources.displayMetrics
                val widthPx = (dm.widthPixels * 0.94f).toInt()

                // Focusable ONLY while sheet is open so Soft Keyboard works smoothly!
                val params = WindowManager.LayoutParams(
                    widthPx,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = 28
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                        blurBehindRadius = 26
                    }
                }

                val tvReply = v.findViewById<TextView>(R.id.tvSheetReply)
                val planRow = v.findViewById<LinearLayout>(R.id.sheetPlanActions)
                val btnAllow = v.findViewById<TextView>(R.id.btnSheetAllow)
                val btnCancel = v.findViewById<TextView>(R.id.btnSheetCancel)
                val etInput = v.findViewById<EditText>(R.id.etSheetInput)
                val btnSend = v.findViewById<TextView>(R.id.btnSheetSend)
                val btnVoice = v.findViewById<TextView>(R.id.btnSheetVoice)
                val btnReadScreen = v.findViewById<TextView>(R.id.btnSheetReadScreen)
                val btnClose = v.findViewById<TextView>(R.id.btnSheetClose)

                ChatManager.setSheetListener { reply, planMsg ->
                    tvReply.text = reply
                    pendingPlanMsg = planMsg
                    planRow.visibility = if (planMsg != null) View.VISIBLE else View.GONE
                }

                fun submitQuery(text: String) {
                    val q = text.trim()
                    if (q.isEmpty()) return
                    etInput.setText("")
                    hideSoftKeyboard(etInput)
                    ChatManager.sendUserMessage(service, q, fromOverlay = true) {
                        closeSheet()
                    }
                }

                btnSend.setOnClickListener { submitQuery(etInput.text.toString()) }
                etInput.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        submitQuery(etInput.text.toString())
                        true
                    } else false
                }

                btnReadScreen.setOnClickListener {
                    submitQuery("এই স্ক্রিনে কী লেখা আছে সংক্ষেপে বলো।")
                }

                btnAllow.setOnClickListener {
                    val plan = pendingPlanMsg ?: return@setOnClickListener
                    pendingPlanMsg = null
                    planRow.visibility = View.GONE
                    closeSheet()
                    ChatManager.approvePlan(service, plan)
                }

                btnCancel.setOnClickListener {
                    val plan = pendingPlanMsg ?: return@setOnClickListener
                    pendingPlanMsg = null
                    planRow.visibility = View.GONE
                    ChatManager.cancelPlan(service, plan)
                }

                btnVoice.setOnClickListener {
                    hideSoftKeyboard(etInput)
                    VoiceProxyActivity.onOverlaySpeechResult = { spoken ->
                        uiHandler.post {
                            etInput.setText(spoken)
                            submitQuery(spoken)
                        }
                    }
                    val intent = Intent(service, VoiceProxyActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    service.startActivity(intent)
                }

                btnClose.setOnClickListener { closeSheet() }

                wm.addView(v, params)
                sheetView = v
            } catch (e: Exception) {
                ConfigStore.log("Sheet open err: ${e.message}")
                pillView?.visibility = View.VISIBLE
            }
        }
    }

    fun closeSheet() {
        uiHandler.post { closeSheetInternal() }
    }

    private fun closeSheetInternal() {
        ChatManager.setSheetListener(null)
        pendingPlanMsg = null
        val v = sheetView
        if (v != null) {
            try {
                val et = v.findViewById<EditText>(R.id.etSheetInput)
                hideSoftKeyboard(et)
                wm.removeView(v)
            } catch (_: Exception) {
            }
            sheetView = null
        }
        pillView?.visibility = View.VISIBLE
    }

    private fun hideSoftKeyboard(view: View?) {
        if (view == null) return
        try {
            val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    fun destroyAll() {
        uiHandler.post {
            closeSheetInternal()
            val p = pillView
            if (p != null) {
                try { wm.removeView(p) } catch (_: Exception) {}
                pillView = null
            }
        }
    }
}
