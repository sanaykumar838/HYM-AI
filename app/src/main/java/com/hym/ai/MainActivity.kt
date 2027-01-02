package com.hym.ai

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CONTACTS = 101
        private const val REQ_NOTIF = 102
        private const val REQ_AUDIO = 103
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var tvChatTitle: TextView
    private lateinit var tvEngineStatus: TextView
    private lateinit var tvContactsBadge: TextView
    private lateinit var tvBatteryBadge: TextView
    private lateinit var btnTogglePill: TextView
    private lateinit var btnOtaUpdate: TextView
    private lateinit var settingsDrawer: ScrollView
    private lateinit var logsDrawer: LinearLayout
    private lateinit var rvChat: RecyclerView
    private lateinit var etGoal: EditText
    private lateinit var btnSend: TextView
    private lateinit var btnMic: TextView
    private lateinit var btnVoiceLang: TextView

    private lateinit var attachPreviewRow: LinearLayout
    private lateinit var ivAttachThumb: ImageView
    private lateinit var sidebarOverlay: FrameLayout
    private lateinit var rvSessions: RecyclerView

    private lateinit var etGroqKeys: EditText
    private lateinit var etGeminiKeys: EditText
    private lateinit var etOrKeys: EditText
    private lateinit var etMaxSteps: EditText
    private lateinit var cbVision: CheckBox
    private lateinit var cbSmartFirst: CheckBox
    private lateinit var cbAlwaysAsk: CheckBox
    private lateinit var tvLogs: TextView

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var voiceHelper: VoiceHelper

    private var pendingRelease: OtaRelease? = null
    private var isDownloadingOta = false
    private var attachedImagePath: String = ""

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            val savedPath = withContext(Dispatchers.IO) {
                ChatImageHelper.saveScaledImageFromUri(this@MainActivity, uri)
            }
            if (savedPath != null) {
                attachedImagePath = savedPath
                val thumb = withContext(Dispatchers.IO) { ChatImageHelper.loadThumbnail(savedPath, 160) }
                if (thumb != null) ivAttachThumb.setImageBitmap(thumb)
                attachPreviewRow.visibility = View.VISIBLE
            } else {
                Toast.makeText(this@MainActivity, "ছবি লোড করা যায়নি", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupChatAndSidebar()
        setupVoice()
        setupListeners()
        loadSettingsIntoUi()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    sidebarOverlay.visibility == View.VISIBLE -> toggleSidebar(false)
                    settingsDrawer.visibility == View.VISIBLE || logsDrawer.visibility == View.VISIBLE ->
                        showDrawer(settings = false, logs = false)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        if (!ConfigStore.hasAnyKey(this)) {
            showDrawer(settings = true, logs = false)
        }
        checkUpdates(manual = false)
    }

    private fun bindViews() {
        tvChatTitle = findViewById(R.id.tvChatTitle)
        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        tvContactsBadge = findViewById(R.id.tvContactsBadge)
        tvBatteryBadge = findViewById(R.id.tvBatteryBadge)
        btnTogglePill = findViewById(R.id.btnTogglePill)
        btnOtaUpdate = findViewById(R.id.btnOtaUpdate)
        settingsDrawer = findViewById(R.id.settingsDrawer)
        logsDrawer = findViewById(R.id.logsDrawer)
        rvChat = findViewById(R.id.rvChat)
        etGoal = findViewById(R.id.etGoal)
        btnSend = findViewById(R.id.btnSend)
        btnMic = findViewById(R.id.btnMic)
        btnVoiceLang = findViewById(R.id.btnVoiceLang)

        attachPreviewRow = findViewById(R.id.attachPreviewRow)
        ivAttachThumb = findViewById(R.id.ivAttachThumb)
        sidebarOverlay = findViewById(R.id.sidebarOverlay)
        rvSessions = findViewById(R.id.rvSessions)

        etGroqKeys = findViewById(R.id.etGroqKeys)
        etGeminiKeys = findViewById(R.id.etGeminiKeys)
        etOrKeys = findViewById(R.id.etOrKeys)
        etMaxSteps = findViewById(R.id.etMaxSteps)
        cbVision = findViewById(R.id.cbVision)
        cbSmartFirst = findViewById(R.id.cbSmartFirst)
        cbAlwaysAsk = findViewById(R.id.cbAlwaysAsk)
        tvLogs = findViewById(R.id.tvLogs)
    }

    private fun setupChatAndSidebar() {
        chatAdapter = ChatAdapter(
            onAllow = { msg ->
                ensureNotifPermission()
                ChatManager.approvePlan(this, msg) { moveTaskToBack(true) }
            },
            onCancel = { msg -> ChatManager.cancelPlan(this, msg) },
            onCopy = { msg ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("hym_msg", msg.text))
                Toast.makeText(this, "Copied!", Toast.LENGTH_SHORT).show()
            },
            onEdit = { msg -> showEditMessageDialog(msg) },
            onRegen = { msg ->
                ensureNotifPermission()
                ChatManager.regenerateReply(this, msg) { moveTaskToBack(true) }
            }
        )
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvChat.layoutManager = lm
        rvChat.adapter = chatAdapter

        sessionAdapter = SessionAdapter(
            onSelect = { session ->
                ChatManager.switchSession(this, session.id)
                tvChatTitle.text = if (session.title == "New Chat") "✦ HYM AI" else session.title
                toggleSidebar(false)
                showDrawer(settings = false, logs = false)
            },
            onRename = { session -> showRenameSessionDialog(session) },
            onDelete = { session ->
                AlertDialog.Builder(this)
                    .setTitle("Delete Chat?")
                    .setMessage("\"${session.title}\" মুছে ফেলতে চাও?")
                    .setPositiveButton("Delete") { _, _ -> ChatManager.deleteSession(this, session.id) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        )
        rvSessions.layoutManager = LinearLayoutManager(this)
        rvSessions.adapter = sessionAdapter
    }

    private fun setupVoice() {
        updateVoiceLangBadge()
        voiceHelper = VoiceHelper(
            ctx = this,
            onListening = { listening -> btnMic.text = if (listening) "🔴" else "🎤" },
            onResult = { spoken ->
                etGoal.setText(spoken)
                etGoal.setSelection(spoken.length)
                sendCurrentInput()
            },
            onError = { err -> Toast.makeText(this, err, Toast.LENGTH_SHORT).show() }
        )
    }

    private fun setupListeners() {
        findViewById<TextView>(R.id.btnOpenSidebar).setOnClickListener { toggleSidebar(true) }
        findViewById<TextView>(R.id.btnCloseSidebar).setOnClickListener { toggleSidebar(false) }
        sidebarOverlay.setOnClickListener { toggleSidebar(false) }

        findViewById<TextView>(R.id.btnOpenFbBrowser).setOnClickListener {
            startActivity(Intent(this, FbBrowserActivity::class.java))
        }

        val startNewChatAction = {
            ChatManager.createNewChat(this)
            clearAttachment()
            tvChatTitle.text = "✦ HYM AI"
            toggleSidebar(false)
            showDrawer(settings = false, logs = false)
            Toast.makeText(this, "New Chat started", Toast.LENGTH_SHORT).show()
        }
        findViewById<TextView>(R.id.btnNewChatTop).setOnClickListener { startNewChatAction() }
        findViewById<TextView>(R.id.btnSidebarNewChat).setOnClickListener { startNewChatAction() }

        findViewById<TextView>(R.id.btnAttachImage).setOnClickListener {
            pickImageLauncher.launch("image/*")
        }
        findViewById<TextView>(R.id.btnRemoveAttach).setOnClickListener { clearAttachment(deleteFile = true) }

        tvEngineStatus.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Turn ON 'HYM AI Engine'", Toast.LENGTH_LONG).show()
        }

        tvContactsBadge.setOnClickListener {
            if (!hasContactsPermission()) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            } else {
                Toast.makeText(this, "Contacts READY", Toast.LENGTH_SHORT).show()
            }
        }

        tvBatteryBadge.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                Toast.makeText(this, "Set HYM AI to 'No restrictions'", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        btnTogglePill.setOnClickListener {
            val svc = HymAccessibilityService.instance
            if (svc == null) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "আগে HYM AI Engine অন করো!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val overlay = svc.overlaySheet ?: return@setOnClickListener
            if (overlay.isPillShowing()) {
                overlay.hidePill()
                Toast.makeText(this, "Floating Glass Pill OFF", Toast.LENGTH_SHORT).show()
            } else {
                overlay.showPill()
                Toast.makeText(this, "Floating Glass Pill ON", Toast.LENGTH_SHORT).show()
            }
            refreshBadges()
        }

        findViewById<TextView>(R.id.btnOpenSettings).setOnClickListener {
            val show = settingsDrawer.visibility != View.VISIBLE
            showDrawer(settings = show, logs = false)
        }

        findViewById<TextView>(R.id.btnOpenLogs).setOnClickListener {
            val show = logsDrawer.visibility != View.VISIBLE
            showDrawer(settings = false, logs = show)
        }

        findViewById<TextView>(R.id.btnCloseLogs).setOnClickListener {
            showDrawer(settings = false, logs = false)
        }

        findViewById<TextView>(R.id.btnCopyXrayReport).setOnClickListener {
            val report = TraceStore.buildReport()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("hym_xray_report", report))
            Toast.makeText(this, "📋 X-Ray Report copied! Paste in chat to debug.", Toast.LENGTH_LONG).show()
        }

        findViewById<TextView>(R.id.btnClearLogs).setOnClickListener { ConfigStore.clearLogs() }

        findViewById<TextView>(R.id.btnClearChat).setOnClickListener {
            ChatManager.clearAll(this)
            tvChatTitle.text = "✦ HYM AI"
            Toast.makeText(this, "Current chat cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<TextView>(R.id.btnMemoryMgr).setOnClickListener { showMemoryDialog() }

        findViewById<TextView>(R.id.btnCheckOta).setOnClickListener {
            Toast.makeText(this, "Checking GitHub Releases...", Toast.LENGTH_SHORT).show()
            checkUpdates(manual = true)
        }

        btnOtaUpdate.setOnClickListener {
            val rel = pendingRelease ?: return@setOnClickListener
            if (isDownloadingOta) return@setOnClickListener
            isDownloadingOta = true
            uiScope.launch {
                val ok = UpdateChecker.downloadAndInstall(this@MainActivity, rel) { status ->
                    btnOtaUpdate.text = status
                }
                isDownloadingOta = false
                if (!ok) {
                    btnOtaUpdate.text = "⬇ UPDATE ${rel.tag} (${rel.sizeMb}) — TAP TO RETRY"
                    Toast.makeText(this@MainActivity, "Allow 'Install unknown apps' then tap again.", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<TextView>(R.id.btnSaveConfig).setOnClickListener {
            val steps = etMaxSteps.text.toString().toIntOrNull() ?: 30
            ConfigStore.save(
                this,
                etGroqKeys.text.toString(),
                etGeminiKeys.text.toString(),
                etOrKeys.text.toString(),
                steps,
                cbVision.isChecked,
                cbSmartFirst.isChecked,
                cbAlwaysAsk.isChecked
            )
            val total = ConfigStore.getGroqKeys(this).size +
                ConfigStore.getGeminiKeys(this).size +
                ConfigStore.getOrKeys(this).size
            Toast.makeText(this, "Saved! Active Keys: $total", Toast.LENGTH_SHORT).show()
            showDrawer(settings = false, logs = false)
        }

        btnVoiceLang.setOnClickListener {
            ConfigStore.toggleVoiceLang(this)
            updateVoiceLangBadge()
        }

        btnMic.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
                return@setOnClickListener
            }
            if (voiceHelper.isListening()) voiceHelper.stop() else voiceHelper.start(ConfigStore.getVoiceLang(this))
        }

        btnSend.setOnClickListener {
            if (ChatManager.isGenerating) {
                ChatManager.stopGeneration(this)
            } else {
                sendCurrentInput()
            }
        }
        etGoal.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND && !ChatManager.isGenerating) {
                sendCurrentInput()
                true
            } else false
        }

        findViewById<TextView>(R.id.chipFbCampaign).setOnClickListener {
            startActivity(Intent(this, FbBrowserActivity::class.java))
        }
        findViewById<TextView>(R.id.chipReadScreen).setOnClickListener {
            submitDirectPrompt("শেষ স্ক্রিনে কী লেখা ছিল সংক্ষেপে বলো।")
        }
        findViewById<TextView>(R.id.chipYtWa).setOnClickListener {
            etGoal.setText("YouTube-e MrBeast search kore 3 no. video WhatsApp-e Suman ke pathao")
            etGoal.setSelection(etGoal.text.length)
            etGoal.requestFocus()
        }
        findViewById<TextView>(R.id.chipStudyAlarm).setOnClickListener {
            submitDirectPrompt("Sokal 7:30-e Study alarm set koro")
        }
        findViewById<TextView>(R.id.chipFbSearch).setOnClickListener {
            etGoal.setText("Facebook-e tech news search koro")
            etGoal.setSelection(etGoal.text.length)
            etGoal.requestFocus()
        }
        findViewById<TextView>(R.id.chipStopNow).setOnClickListener {
            ChatManager.stopGeneration(this)
            AgentEngine.stop(HymAccessibilityService.instance)
            Toast.makeText(this, "Stopped", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleSidebar(open: Boolean) {
        sidebarOverlay.visibility = if (open) View.VISIBLE else View.GONE
    }

    private fun clearAttachment(deleteFile: Boolean = false) {
        if (deleteFile && attachedImagePath.isNotBlank()) {
            try { File(attachedImagePath).delete() } catch (_: Exception) {}
        }
        attachedImagePath = ""
        attachPreviewRow.visibility = View.GONE
        ivAttachThumb.setImageDrawable(null)
    }

    private fun updateSendButtonState(generating: Boolean) {
        if (generating) {
            btnSend.text = "⏹"
            btnSend.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            btnSend.setBackgroundResource(R.drawable.bg_btn_danger)
        } else {
            btnSend.text = "➤"
            btnSend.setTextColor(0xFF06101B.toInt())
            btnSend.setBackgroundResource(R.drawable.bg_btn_primary)
        }
    }

    private fun sendCurrentInput() {
        val text = etGoal.text.toString().trim()
        val img = attachedImagePath
        if (text.isEmpty() && img.isEmpty()) return
        etGoal.setText("")
        clearAttachment()
        showDrawer(settings = false, logs = false)
        ensureNotifPermission()
        ChatManager.sendUserMessage(this, text, fromOverlay = false, imagePath = img) {
            moveTaskToBack(true)
        }
    }

    private fun submitDirectPrompt(text: String) {
        ensureNotifPermission()
        ChatManager.sendUserMessage(this, text, fromOverlay = false) {
            moveTaskToBack(true)
        }
    }

    private fun showEditMessageDialog(msg: ChatMessage) {
        val et = EditText(this).apply {
            setText(msg.text)
            setSelection(msg.text.length)
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ Edit Message")
            .setView(et)
            .setPositiveButton("Resend") { _, _ ->
                val updated = et.text.toString().trim()
                if (updated.isNotEmpty()) {
                    ensureNotifPermission()
                    ChatManager.editAndResend(this, msg, updated) { moveTaskToBack(true) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenameSessionDialog(session: ChatSession) {
        val et = EditText(this).apply {
            setText(session.title)
            setSelection(session.title.length)
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ Rename Chat")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                val title = et.text.toString().trim()
                if (title.isNotEmpty()) {
                    ChatManager.renameSession(this, session.id, title)
                    val curTitle = ChatManager.getActiveTitle(this)
                    tvChatTitle.text = if (curTitle == "New Chat") "✦ HYM AI" else curTitle
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDrawer(settings: Boolean, logs: Boolean) {
        settingsDrawer.visibility = if (settings) View.VISIBLE else View.GONE
        logsDrawer.visibility = if (logs) View.VISIBLE else View.GONE
        rvChat.visibility = if (settings || logs) View.GONE else View.VISIBLE
    }

    private fun showMemoryDialog() {
        val facts = MemoryStore.getFacts(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(42, 24, 42, 16)
        }
        val listText = if (facts.isEmpty()) {
            "এখনো কোনো মেমোরি সেভ নেই।\nচ্যাটে বলো 'মনে রেখো বস = 017...' অথবা নিচে যোগ করো:"
        } else {
            facts.entries.joinToString("\n") { "• ${it.key} → ${it.value}" }
        }
        val tv = TextView(this).apply {
            text = listText
            textSize = 13f
        }
        val etKey = EditText(this).apply { hint = "নাম / শর্টকাট (যেমন: Boss)" }
        val etVal = EditText(this).apply { hint = "মান / নম্বর (যেমন: 017...)" }
        container.addView(tv)
        container.addView(etKey)
        container.addView(etVal)

        AlertDialog.Builder(this)
            .setTitle("🧠 Nickname & Memory")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val k = etKey.text.toString().trim()
                val v = etVal.text.toString().trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    MemoryStore.saveFact(this, k, v)
                    Toast.makeText(this, "Saved: $k", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Clear All") { _, _ ->
                for (k in facts.keys) MemoryStore.removeFact(this, k)
                Toast.makeText(this, "Memory cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun checkUpdates(manual: Boolean) {
        uiScope.launch {
            val rel = UpdateChecker.checkLatest(this@MainActivity)
            if (rel != null) {
                pendingRelease = rel
                btnOtaUpdate.text = "⬇ UPDATE AVAILABLE (${rel.tag} • ${rel.sizeMb}) — TAP TO INSTALL"
                btnOtaUpdate.visibility = View.VISIBLE
            } else if (manual) {
                Toast.makeText(this@MainActivity, "Latest version installed!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBadges()
        ConfigStore.setLogListener { text -> tvLogs.text = text }
        ChatManager.setListeners(
            ctx = this,
            onMessages = { list ->
                chatAdapter.submitList(list)
                if (list.isNotEmpty()) rvChat.scrollToPosition(list.size - 1)
                val title = ChatManager.getActiveTitle(this)
                tvChatTitle.text = if (title == "New Chat") "✦ HYM AI" else title
            },
            onSessions = { list, actId ->
                sessionAdapter.submit(list, actId)
            },
            onGenerating = { gen ->
                updateSendButtonState(gen)
            }
        )
    }

    override fun onPause() {
        ConfigStore.setLogListener(null)
        ChatManager.setListeners(this, null, null, null)
        voiceHelper.stop()
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshBadges()
        if (requestCode == REQ_AUDIO && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            voiceHelper.start(ConfigStore.getVoiceLang(this))
        }
    }

    private fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    private fun updateVoiceLangBadge() {
        val lang = ConfigStore.getVoiceLang(this)
        btnVoiceLang.text = if (lang.startsWith("bn")) "BN" else "EN"
    }

    private fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshBadges() {
        val ready = HymAccessibilityService.instance != null
        tvEngineStatus.text = if (ready) "● ENGINE OK" else "● ENABLE ENGINE"
        tvEngineStatus.setTextColor(ContextCompat.getColor(this, if (ready) R.color.neon_green else R.color.neon_red))

        val contactsOk = hasContactsPermission()
        tvContactsBadge.text = if (contactsOk) "● CONTACTS OK" else "● CONTACTS"
        tvContactsBadge.setTextColor(ContextCompat.getColor(this, if (contactsOk) R.color.neon_green else R.color.neon_yellow))

        val batOk = isBatteryUnrestricted()
        tvBatteryBadge.text = if (batOk) "● ANTI-KILL ON" else "● ANTI-KILL"
        tvBatteryBadge.setTextColor(ContextCompat.getColor(this, if (batOk) R.color.neon_green else R.color.neon_yellow))

        val pillOn = HymAccessibilityService.instance?.overlaySheet?.isPillShowing() == true
        btnTogglePill.setTextColor(ContextCompat.getColor(this, if (pillOn) R.color.neon_cyan else R.color.text_primary))
    }

    private fun loadSettingsIntoUi() {
        etGroqKeys.setText(ConfigStore.getGroqRaw(this))
        etGeminiKeys.setText(ConfigStore.getGeminiRaw(this))
        etOrKeys.setText(ConfigStore.getOrRaw(this))
        etMaxSteps.setText(ConfigStore.getMaxSteps(this).toString())
        cbVision.isChecked = ConfigStore.isVisionEnabled(this)
        cbSmartFirst.isChecked = ConfigStore.isSmartFirst(this)
        cbAlwaysAsk.isChecked = ConfigStore.isAlwaysAsk(this)
    }
}
