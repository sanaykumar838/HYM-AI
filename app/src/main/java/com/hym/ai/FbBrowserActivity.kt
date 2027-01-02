package com.hym.ai

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.random.Random

class FbBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_PROMPT = "auto_prompt"
        const val EXTRA_AUTO_BATCH = "auto_batch"
        const val EXTRA_CHAT_MSG_ID = "chat_msg_id"

        private const val CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.6613.127 Mobile Safari/537.36"
        private const val FB_HOME_URL = "https://m.facebook.com/"
        private const val FB_YOUR_GROUPS_URL = "https://m.facebook.com/groups/?category=membership"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var runnerJob: Job? = null

    private lateinit var webView: WebView
    private lateinit var tvFbStatus: TextView
    private lateinit var btnFbVault: TextView
    private lateinit var campaignBanner: LinearLayout
    private lateinit var tvCampaignProgress: TextView
    private lateinit var btnCampaignPause: TextView

    @Volatile private var isPaused = false
    @Volatile private var pageLoadedFlag = false

    // Silent campaign image injection vs manual gallery picker
    private var pendingCampaignImageUri: Uri? = null
    private var manualFileCallback: ValueCallback<Array<Uri>>? = null
    private var selectedCampaignImagePath: String = ""
    private var activeImageLabelTv: TextView? = null

    private val manualUploadPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val cb = manualFileCallback
        manualFileCallback = null
        if (cb != null) {
            cb.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        }
    }

    private val campaignImagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                ChatImageHelper.saveScaledImageFromUri(this@FbBrowserActivity, uri, maxDim = 1280)
            }
            if (saved != null) {
                selectedCampaignImagePath = saved
                activeImageLabelTv?.text = "✅ Image attached (Unique hash per group)"
                Toast.makeText(this@FbBrowserActivity, "ছবি সেট হয়েছে!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fb_browser)

        webView = findViewById(R.id.fbWebView)
        tvFbStatus = findViewById(R.id.tvFbStatus)
        btnFbVault = findViewById(R.id.btnFbVault)
        campaignBanner = findViewById(R.id.campaignBanner)
        tvCampaignProgress = findViewById(R.id.tvCampaignProgress)
        btnCampaignPause = findViewById(R.id.btnCampaignPause)

        setupWebView()
        setupButtons()
        refreshVaultBadge()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        val autoPrompt = intent.getStringExtra(EXTRA_AUTO_PROMPT).orEmpty()
        val autoBatch = intent.getIntExtra(EXTRA_AUTO_BATCH, 6)
        val chatMsgId = intent.getLongExtra(EXTRA_CHAT_MSG_ID, -1L)

        webView.loadUrl(FB_HOME_URL)

        if (autoPrompt.isNotBlank()) {
            // Open pre-filled Campaign Dialog right away for user confirmation
            scope.launch {
                delay(650)
                showCampaignDialog(prefillPrompt = autoPrompt, prefillBatch = autoBatch, chatMsgId = chatMsgId)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = CHROME_MOBILE_UA
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString().orEmpty()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    return false
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoadedFlag = true
                CookieManager.getInstance().flush()
                if (runnerJob?.isActive != true) {
                    val shortUrl = url.orEmpty().removePrefix("https://").take(45)
                    tvFbStatus.text = shortUrl.ifBlank { "Loaded" }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                // Silent automatic image attach during Campaign Runner!
                val autoUri = pendingCampaignImageUri
                if (autoUri != null) {
                    pendingCampaignImageUri = null
                    filePathCallback.onReceiveValue(arrayOf(autoUri))
                    return true
                }
                manualFileCallback?.onReceiveValue(null)
                manualFileCallback = filePathCallback
                manualUploadPicker.launch("image/*")
                return true
            }
        }
    }

    private fun setupButtons() {
        findViewById<TextView>(R.id.btnFbBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnFbReload).setOnClickListener { webView.reload() }
        findViewById<TextView>(R.id.btnFbYourGroups).setOnClickListener {
            tvFbStatus.text = "Loading Your Groups..."
            webView.loadUrl(FB_YOUR_GROUPS_URL)
        }
        findViewById<TextView>(R.id.btnFbScrape).setOnClickListener { runAutoScrapeGroups() }
        findViewById<TextView>(R.id.btnFbImport).setOnClickListener { showImportDialog() }
        findViewById<TextView>(R.id.btnFbVault).setOnClickListener { showVaultDialog() }
        findViewById<TextView>(R.id.btnFbRunCampaign).setOnClickListener {
            showCampaignDialog("", 6, -1L)
        }
        findViewById<TextView>(R.id.btnFbMentionReply).setOnClickListener {
            showMentionReplyDialog()
        }

        btnCampaignPause.setOnClickListener {
            isPaused = !isPaused
            btnCampaignPause.text = if (isPaused) "RESUME" else "PAUSE"
            tvFbStatus.text = if (isPaused) "⏸ Paused by user" else "▶ Resumed"
        }

        findViewById<TextView>(R.id.btnCampaignStop).setOnClickListener {
            stopRunner("⏹ ক্যাম্পেইন থামানো হয়েছে।")
        }
    }

    private fun refreshVaultBadge() {
        val st = GroupVault.getStats(this)
        btnFbVault.text = "📋 Vault (${st.pending}/${st.total})"
    }

    // ==================== 1. AUTO-SCRAPE JOINED GROUPS ====================
    private fun runAutoScrapeGroups() {
        if (runnerJob?.isActive == true) {
            Toast.makeText(this, "আগে চলমান কাজ থামাও।", Toast.LENGTH_SHORT).show()
            return
        }
        runnerJob = scope.launch {
            try {
                campaignBanner.visibility = View.VISIBLE
                tvCampaignProgress.text = "⚡ Auto-scrolling & scraping joined groups..."
                tvFbStatus.text = "Scraping groups..."

                val curUrl = webView.url.orEmpty()
                if (!curUrl.contains("/groups")) {
                    loadAndWait(FB_YOUR_GROUPS_URL)
                    delay(2400)
                }

                // Scroll 6 times to load 60-70 groups in DOM
                for (i in 1..6) {
                    tvCampaignProgress.text = "⚡ Loading groups list ($i/6)..."
                    evalJs("window.scrollBy(0, 1200); 'ok';")
                    delay(1200)
                }

                val jsScrape = """
                    (function(){
                        var anchors = document.querySelectorAll('a[href*="/groups/"]');
                        var map = {};
                        for (var i = 0; i < anchors.length; i++) {
                            var a = anchors[i];
                            var href = a.href || '';
                            var m = href.match(/facebook\.com\/groups\/([a-zA-Z0-9._-]+)/i);
                            if (!m) continue;
                            var slug = m[1];
                            if (/^(feed|discover|joins|create|notifications|search|categories)$/i.test(slug)) continue;
                            var rawText = (a.innerText || a.getAttribute('aria-label') || '').trim();
                            var lines = rawText.split(/\n+/).map(function(x){return x.trim();}).filter(function(x){return x.length > 1;});
                            var name = lines.length > 0 ? lines[0] : ('Group ' + slug);
                            if (name.toLowerCase() === 'visit' || name.toLowerCase() === 'open') name = 'Group ' + slug;
                            if (!map[slug]) map[slug] = {name: name.slice(0, 64), url: 'https://m.facebook.com/groups/' + slug + '/'};
                        }
                        var out = [];
                        for (var k in map) out.push(map[k]);
                        return JSON.stringify(out);
                    })();
                """.trimIndent()

                val rawJson = evalJs(jsScrape)
                val pairs = ArrayList<Pair<String, String>>()
                try {
                    val arr = JSONArray(rawJson)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val nm = o.optString("name")
                        val u = o.optString("url")
                        if (u.isNotBlank()) pairs.add(Pair(nm, u))
                    }
                } catch (_: Exception) {
                }

                val added = GroupVault.mergeScrapedGroups(this@FbBrowserActivity, pairs)
                refreshVaultBadge()
                val st = GroupVault.getStats(this@FbBrowserActivity)
                Toast.makeText(
                    this@FbBrowserActivity,
                    "✅ নতুন $added টি গ্রুপ যোগ হয়েছে! মোট Vault: ${st.total}টি",
                    Toast.LENGTH_LONG
                ).show()
                ConfigStore.log("[FB_VAULT] Scraped ${pairs.size} links -> +$added new (total=${st.total})")
            } finally {
                campaignBanner.visibility = View.GONE
            }
        }
    }

    // ==================== 2. BULK IMPORT & VAULT DIALOGS ====================
    private fun showImportDialog() {
        val et = EditText(this).apply {
            hint = "একসাথে ৬০–৭০টা Facebook group URL পেস্ট করো (প্রতি লাইনে ১টা)..."
            minLines = 6
            maxLines = 12
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("➕ Bulk Import Group URLs")
            .setView(et)
            .setPositiveButton("Import") { _, _ ->
                val added = GroupVault.importFromBulkText(this, et.text.toString())
                refreshVaultBadge()
                Toast.makeText(this, "✅ $added টি নতুন গ্রুপ Vault-এ সেভ হয়েছে!", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showVaultDialog() {
        val all = GroupVault.loadAll(this)
        val st = GroupVault.getStats(this)
        val sb = StringBuilder()
        sb.append("Total: ${st.total} | ⏳ Pending: ${st.pending} | ✅ Posted: ${st.posted} | ⏭ Skipped: ${st.skipped}\n\n")
        if (all.isEmpty()) {
            sb.append("Vault খালি!\n'👥 Your Groups' খুলে '⚡ Auto-Scrape' চাপো অথবা '➕ Import URLs' দিয়ে ৬০–৭০টা লিংক পেস্ট করো।")
        } else {
            all.forEachIndexed { idx, g ->
                val icon = when (g.status) {
                    "POSTED" -> "✅"
                    "SKIPPED" -> "⏭"
                    else -> "⏳"
                }
                val note = if (g.note.isNotBlank()) " (${g.note})" else ""
                sb.append("${idx + 1}. $icon ${g.name}$note\n")
            }
        }

        val sv = ScrollView(this).apply {
            val tv = TextView(this@FbBrowserActivity).apply {
                text = sb.toString()
                textSize = 12f
                setPadding(36, 24, 36, 24)
            }
            addView(tv)
        }

        AlertDialog.Builder(this)
            .setTitle("📋 Group Vault (${st.pending}/${st.total} Pending)")
            .setView(sv)
            .setPositiveButton("Close", null)
            .setNeutralButton("↻ Reset Round") { _, _ ->
                val n = GroupVault.resetAllToPending(this)
                refreshVaultBadge()
                Toast.makeText(this, "🔄 $n টি গ্রুপ আবার PENDING করা হলো!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("🗑 Clear All") { _, _ ->
                GroupVault.clearAll(this)
                refreshVaultBadge()
                Toast.makeText(this, "Vault cleared", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ==================== 3. SAFE CAMPAIGN RUNNER (6-7 GROUPS/BATCH) ====================
    private fun showCampaignDialog(prefillPrompt: String, prefillBatch: Int, chatMsgId: Long) {
        val st = GroupVault.getStats(this)
        if (st.total == 0) {
            Toast.makeText(this, "আগে '⚡ Auto-Scrape' বা '➕ Import URLs' দিয়ে গ্রুপ অ্যাড করো!", Toast.LENGTH_LONG).show()
            return
        }
        if (st.pending == 0) {
            AlertDialog.Builder(this)
                .setTitle("🎉 সব গ্রুপে পোস্ট শেষ!")
                .setMessage("তোমার সব ${st.total}টি গ্রুপ হয়ে গেছে। নতুন রাউন্ড শুরু করতে চাও?")
                .setPositiveButton("Reset & Start") { _, _ ->
                    GroupVault.resetAllToPending(this)
                    refreshVaultBadge()
                    showCampaignDialog(prefillPrompt, prefillBatch, chatMsgId)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }

        val tvInfo = TextView(this).apply {
            text = "Vault Status: ⏳ ${st.pending} Pending / ${st.total} Total\n(আগের পোস্ট করা গ্রুপ অটোমেটিক বাদ যাবে)"
            textSize = 12f
        }
        val etPost = EditText(this).apply {
            hint = "পোস্টের মূল লেখা বা হুক (যেমন: ফ্রি AI অ্যাপ নিয়ে পোস্ট যাতে মানুষ 'কিভাবে' কমেন্ট করে)"
            setText(prefillPrompt)
            minLines = 3
        }
        val etCount = EditText(this).apply {
            hint = "কয়টা গ্রুপে পোস্ট করবে? (যেমন: 6 বা 7)"
            setText(prefillBatch.toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etDelayMin = EditText(this).apply {
            hint = "প্রতি পোস্টের মাঝে ন্যূনতম বিরতি (সেকেন্ড, সেফ: 90)"
            setText("90")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val cbRewrite = CheckBox(this).apply {
            text = "AI Auto-Rewrite (প্রতি গ্রুপে ইউনিক লেখা — Anti-Spam)"
            isChecked = true
        }
        val tvImgStatus = TextView(this).apply {
            text = if (selectedCampaignImagePath.isNotBlank()) "✅ Image attached (Tap to change)" else "🖼 + Attach Image (Optional — Unique hash per group)"
            textSize = 12f
            setPadding(0, 18, 0, 10)
            setOnClickListener { campaignImagePicker.launch("image/*") }
        }
        activeImageLabelTv = tvImgStatus

        container.addView(tvInfo)
        container.addView(etPost)
        container.addView(etCount)
        container.addView(etDelayMin)
        container.addView(cbRewrite)
        container.addView(tvImgStatus)

        AlertDialog.Builder(this)
            .setTitle("🚀 Safe Group Post Batch")
            .setView(container)
            .setPositiveButton("Start Safe Batch") { _, _ ->
                val basePost = etPost.text.toString().trim()
                if (basePost.isEmpty()) {
                    Toast.makeText(this, "পোস্টের লেখা দাও!", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val count = (etCount.text.toString().toIntOrNull() ?: 6).coerceIn(1, 10)
                val minDelaySec = (etDelayMin.text.toString().toIntOrNull() ?: 90).coerceIn(25, 400)
                startSafeBatch(
                    basePrompt = basePost,
                    batchCount = count,
                    minDelaySec = minDelaySec,
                    useAiRewrite = cbRewrite.isChecked,
                    imagePath = selectedCampaignImagePath,
                    chatMsgId = chatMsgId
                )
            }
            .setNeutralButton("Clear Img") { _, _ ->
                selectedCampaignImagePath = ""
                Toast.makeText(this, "Image cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startSafeBatch(
        basePrompt: String,
        batchCount: Int,
        minDelaySec: Int,
        useAiRewrite: Boolean,
        imagePath: String,
        chatMsgId: Long
    ) {
        stopRunner("")
        val batch = GroupVault.getNextPendingBatch(this, batchCount)
        if (batch.isEmpty()) return

        isPaused = false
        btnCampaignPause.text = "PAUSE"
        campaignBanner.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        HymForegroundService.startGuard(this, "FB Batch: 0/${batch.size}")
        TraceStore.startRun("FB Safe Batch (${batch.size} groups): ${basePrompt.take(80)}")

        runnerJob = scope.launch {
            var postedCount = 0
            var skippedCount = 0
            var abortedReason = ""

            try {
                for ((idx, group) in batch.withIndex()) {
                    val num = idx + 1
                    waitWhilePaused()

                    updateProgress("[$num/${batch.size}] Opening ${group.name}...")
                    HymForegroundService.updateGuard(this@FbBrowserActivity, "FB Post $num/${batch.size}: ${group.name}")
                    ConfigStore.log("[FB_BATCH] ($num/${batch.size}) Loading ${group.name} -> ${group.url}")

                    loadAndWait(group.url)
                    delay(2800)
                    waitWhilePaused()

                    // 1. HARD CHECKPOINT / BLOCK / LOGIN KILL-SWITCH
                    val danger = checkDangerOrLogin()
                    if (danger != null) {
                        abortedReason = danger
                        ConfigStore.log("[🛡️ FB KILL-SWITCH] ABORTED! Reason: $danger")
                        TraceStore.recordStep(num, "fb_browser", listOf(group.name), "Safety", "ABORT", danger, "BLOCKED")
                        showKillSwitchAlert(danger)
                        break
                    }

                    // 2. PRE-POST SCANNER (Join / Paused / Buy-Sell -> Discussion)
                    val scan = scanGroupState()
                    when (scan) {
                        "NOT_JOINED" -> {
                            GroupVault.markStatus(this@FbBrowserActivity, group.id, "SKIPPED", "Not joined")
                            skippedCount++
                            refreshVaultBadge()
                            ConfigStore.log("[FB_BATCH] Skipped ${group.name}: Not joined")
                            TraceStore.recordStep(num, "fb_browser", listOf(group.name), "Scanner", "SKIP", "Not joined", "SKIP")
                            continue
                        }
                        "PAUSED" -> {
                            GroupVault.markStatus(this@FbBrowserActivity, group.id, "SKIPPED", "Group paused/closed")
                            skippedCount++
                            refreshVaultBadge()
                            ConfigStore.log("[FB_BATCH] Skipped ${group.name}: Paused/Closed")
                            TraceStore.recordStep(num, "fb_browser", listOf(group.name), "Scanner", "SKIP", "Paused", "SKIP")
                            continue
                        }
                        "BUY_SELL" -> {
                            updateProgress("[$num/${batch.size}] Buy/Sell detected → switching to Discussion...")
                            clickDiscussionTab()
                            delay(2400)
                        }
                    }

                    // 3. HUMAN BROWSING SIMULATION (Random Scroll 4-7s)
                    updateProgress("[$num/${batch.size}] Browsing naturally...")
                    evalJs("window.scrollBy({top: 320, behavior: 'smooth'}); 'ok';")
                    delay(Random.nextLong(2200L, 3800L))
                    evalJs("window.scrollTo({top: 0, behavior: 'smooth'}); 'ok';")
                    delay(Random.nextLong(1600L, 2800L))
                    waitWhilePaused()

                    // 4. GENERATE UNIQUE ANTI-SPAM POST TEXT
                    updateProgress("[$num/${batch.size}] Preparing unique post...")
                    val uniqueText = if (useAiRewrite && ConfigStore.hasAnyKey(this@FbBrowserActivity)) {
                        withContext(Dispatchers.IO) {
                            AiClient.rewritePostForGroup(this@FbBrowserActivity, basePrompt, group.name, num)
                        }
                    } else {
                        basePrompt
                    }

                    // 5. OPEN COMPOSER
                    updateProgress("[$num/${batch.size}] Opening composer...")
                    val composerOpened = openGroupComposer()
                    if (!composerOpened) {
                        GroupVault.markStatus(this@FbBrowserActivity, group.id, "SKIPPED", "Composer not found")
                        skippedCount++
                        refreshVaultBadge()
                        ConfigStore.log("[FB_BATCH] Skipped ${group.name}: Composer button not found")
                        TraceStore.recordStep(num, "fb_browser", listOf(group.name), "DOM", "SKIP", "No composer", "NO")
                        continue
                    }
                    delay(2600)
                    waitWhilePaused()

                    // 6. OPTIONAL HASH-SHIFTED IMAGE ATTACH
                    if (imagePath.isNotBlank()) {
                        updateProgress("[$num/${batch.size}] Attaching unique-hash image...")
                        val variantFile = withContext(Dispatchers.IO) {
                            ImageHashShifter.createUniqueVariant(this@FbBrowserActivity, imagePath)
                        }
                        if (variantFile != null) {
                            val uri = FileProvider.getUriForFile(
                                this@FbBrowserActivity,
                                "${packageName}.fileprovider",
                                variantFile
                            )
                            pendingCampaignImageUri = uri
                            triggerComposerPhotoInput()
                            delay(3400)
                        }
                    }

                    // 7. INJECT UNIQUE TEXT INTO COMPOSER
                    updateProgress("[$num/${batch.size}] Typing unique post...")
                    val typed = injectComposerText(uniqueText)
                    if (!typed) {
                        GroupVault.markStatus(this@FbBrowserActivity, group.id, "SKIPPED", "Text input not found")
                        skippedCount++
                        refreshVaultBadge()
                        ConfigStore.log("[FB_BATCH] Skipped ${group.name}: Textarea not found")
                        TraceStore.recordStep(num, "fb_browser", listOf(group.name), "DOM", "SKIP", "No textarea", "NO")
                        continue
                    }
                    delay(Random.nextLong(2200L, 3500L))
                    waitWhilePaused()

                    // 8. CLICK POST BUTTON
                    updateProgress("[$num/${batch.size}] Publishing post...")
                    val clickedPost = clickPublishPostButton()
                    if (!clickedPost) {
                        GroupVault.markStatus(this@FbBrowserActivity, group.id, "SKIPPED", "Post btn not found")
                        skippedCount++
                        refreshVaultBadge()
                        ConfigStore.log("[FB_BATCH] Skipped ${group.name}: Post button not found")
                        TraceStore.recordStep(num, "fb_browser", listOf(group.name), "DOM", "SKIP", "No Post btn", "NO")
                        continue
                    }

                    delay(4200)
                    // Re-check for sudden post-block warning
                    val postDanger = checkDangerOrLogin()
                    if (postDanger != null) {
                        abortedReason = postDanger
                        ConfigStore.log("[🛡️ FB KILL-SWITCH AFTER POST] $postDanger")
                        showKillSwitchAlert(postDanger)
                        break
                    }

                    val note = detectPendingApprovalNote()
                    GroupVault.markStatus(this@FbBrowserActivity, group.id, "POSTED", note)
                    postedCount++
                    refreshVaultBadge()
                    ConfigStore.log("[FB_BATCH] ✅ POSTED ($num/${batch.size}) ${group.name} [$note]")
                    TraceStore.recordStep(num, "fb_browser", listOf(group.name), "Browser", "POSTED", note.ifBlank { "Published" }, "YES")

                    // 9. HUMAN PACING RANDOM DELAY BEFORE NEXT GROUP
                    if (idx < batch.lastIndex) {
                        val maxDelay = minDelaySec + 65
                        val waitSec = Random.nextInt(minDelaySec, maxDelay + 1)
                        for (rem in waitSec downTo 1) {
                            waitWhilePaused()
                            val mins = rem / 60
                            val secs = rem % 60
                            updateProgress("✅ $postedCount/${batch.size} Done • Next in ${mins}m ${secs}s")
                            delay(1000)
                        }
                    }
                }
            } catch (_: CancellationException) {
                abortedReason = "Stopped by user"
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                HymForegroundService.stopGuard(this@FbBrowserActivity)
                campaignBanner.visibility = View.GONE
                refreshVaultBadge()

                val st = GroupVault.getStats(this@FbBrowserActivity)
                val report = buildString {
                    if (abortedReason.isNotBlank()) append("⚠️ FB ব্যাচ থামানো হয়েছে ($abortedReason)\n")
                    else append("✅ FB গ্রুপ ব্যাচ সম্পন্ন!\n")
                    append("• Posted: $postedCount টি\n")
                    append("• Skipped: $skippedCount টি\n")
                    append("• Vault বাকি আছে: ${st.pending}/${st.total} টি")
                }
                tvFbStatus.text = "Done: $postedCount Posted, $skippedCount Skipped"
                TraceStore.finishRun(report)
                if (chatMsgId != -1L) {
                    ChatManager.updatePlanState(this@FbBrowserActivity, chatMsgId, if (postedCount > 0) "done" else "failed")
                }
                ChatManager.postSystemReport(this@FbBrowserActivity, report)
            }
        }
    }

    // ==================== 4. @PAGENAME COMMENT MENTION HELPER ====================
    private fun showMentionReplyDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val tvNote = TextView(this).apply {
            text = "বর্তমানে খোলা পোস্টে যেসব কমেন্টে টার্গেট শব্দ আছে, সেগুলোতে সেফ গ্যাপ দিয়ে @Page মেনশন রিপ্লাই করবে।"
            textSize = 12f
        }
        val etKeyword = EditText(this).apply {
            hint = "কমেন্ট কিওয়ার্ড (কমা দিয়ে, যেমন: কিভাবে,link,নাম,kivabe)"
            setText("কিভাবে,kivabe,link,নাম,how")
        }
        val etReply = EditText(this).apply {
            hint = "রিপ্লাই মেসেজ (যেমন: পুরো টিউটোরিয়াল এখানে দেওয়া আছে 👉 @Hacked Your Mind)"
            minLines = 2
        }
        val etLimit = EditText(this).apply {
            hint = "সর্বোচ্চ কয়জনকে রিপ্লাই (সেফ: 5)"
            setText("5")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        container.addView(tvNote)
        container.addView(etKeyword)
        container.addView(etReply)
        container.addView(etLimit)

        AlertDialog.Builder(this)
            .setTitle("💬 Comment @Mention Helper")
            .setView(container)
            .setPositiveButton("Start Replies") { _, _ ->
                val keys = etKeyword.text.toString().split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                val replyMsg = etReply.text.toString().trim()
                val limit = (etLimit.text.toString().toIntOrNull() ?: 5).coerceIn(1, 12)
                if (replyMsg.isEmpty()) return@setPositiveButton
                runCommentReplyAssist(keys, replyMsg, limit)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runCommentReplyAssist(keywords: List<String>, replyText: String, limit: Int) {
        stopRunner("")
        isPaused = false
        campaignBanner.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        runnerJob = scope.launch {
            var replied = 0
            try {
                val keysJson = JSONArray(keywords).toString()
                for (attempt in 1..limit) {
                    waitWhilePaused()
                    updateProgress("💬 Finding matching comment ($attempt/$limit)...")
                    val findJs = """
                        (function(){
                            var keys = $keysJson;
                            var replies = Array.from(document.querySelectorAll('a, div[role="button"], span[role="button"], button'))
                                .filter(function(el){
                                    if (el.dataset && el.dataset.hymReplied) return false;
                                    var t = (el.innerText || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                    return t === 'reply' || t === 'উত্তর দিন';
                                });
                            for (var i = 0; i < replies.length; i++) {
                                var btn = replies[i];
                                var card = btn.closest('div[role="article"]') || btn.parentElement.parentElement.parentElement;
                                var body = ((card && card.innerText) || '').toLowerCase();
                                var matched = keys.length === 0 || keys.some(function(k){ return body.indexOf(k) !== -1; });
                                if (matched) {
                                    btn.dataset.hymReplied = '1';
                                    btn.scrollIntoView({block:'center'});
                                    btn.click();
                                    return 'CLICKED';
                                }
                            }
                            return 'NONE';
                        })();
                    """.trimIndent()

                    val res = evalJs(findJs)
                    if (res != "CLICKED") break
                    delay(1800)

                    val typed = injectComposerText(replyText)
                    if (!typed) break
                    delay(1600)

                    // Tap Send / Reply submit button
                    val sent = evalJs("""
                        (function(){
                            var btns = Array.from(document.querySelectorAll('button, div[role="button"]'));
                            for (var i = btns.length - 1; i >= 0; i--) {
                                var b = btns[i];
                                var t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                                if (t === 'post' || t === 'send' || t === 'comment' || t === 'পাঠান' || t === 'পোস্ট') {
                                    b.click();
                                    return 'SENT';
                                }
                            }
                            return 'NO_BTN';
                        })();
                    """.trimIndent())

                    if (sent == "SENT") {
                        replied++
                        ConfigStore.log("[FB_REPLY] Replied #$replied")
                        val gap = Random.nextInt(18, 34)
                        for (r in gap downTo 1) {
                            waitWhilePaused()
                            updateProgress("💬 Replied $replied/$limit • Next in ${r}s")
                            delay(1000)
                        }
                    } else {
                        break
                    }
                }
                Toast.makeText(this@FbBrowserActivity, "✅ $replied টি কমেন্টে রিপ্লাই সম্পন্ন!", Toast.LENGTH_LONG).show()
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                campaignBanner.visibility = View.GONE
            }
        }
    }

    // ==================== 5. DOM + GESTURE HELPERS ====================
    private suspend fun checkDangerOrLogin(): String? {
        val js = """
            (function(){
                var txt = (document.body && document.body.innerText || '').toLowerCase();
                var u = (location.href || '').toLowerCase();
                if (u.indexOf('checkpoint') !== -1 || txt.indexOf('confirm your identity') !== -1) return 'Facebook Checkpoint detected';
                if (txt.indexOf('temporarily blocked') !== -1 || txt.indexOf("you can't post") !== -1 || txt.indexOf('account is restricted') !== -1) return 'Temporary Posting Block detected';
                if (txt.indexOf('went against our community') !== -1) return 'Community Standards Warning detected';
                if (document.querySelector('input[name="pass"]') && txt.indexOf('log in') !== -1) return 'Facebook Not Logged In (Please login first)';
                return 'SAFE';
            })();
        """.trimIndent()
        val res = evalJs(js)
        return if (res == "SAFE" || res.isBlank()) null else res
    }

    private suspend fun scanGroupState(): String {
        val js = """
            (function(){
                var txt = (document.body && document.body.innerText || '').toLowerCase().slice(0, 2600);
                if (txt.indexOf('group is paused') !== -1 || txt.indexOf('posting is turned off') !== -1) return 'PAUSED';
                var hasComposer = txt.indexOf('write something') !== -1 || txt.indexOf('কিছু লিখুন') !== -1 || txt.indexOf('start a discussion') !== -1 || txt.indexOf('create a public post') !== -1;
                if (!hasComposer && (txt.indexOf('join group') !== -1 || txt.indexOf('গ্রুপে যোগ দিন') !== -1)) return 'NOT_JOINED';
                if (txt.indexOf('sell something') !== -1 || txt.indexOf('কিছু বিক্রি করুন') !== -1) return 'BUY_SELL';
                return 'OK';
            })();
        """.trimIndent()
        return evalJs(js)
    }

    private suspend fun clickDiscussionTab() {
        evalJs("""
            (function(){
                var els = Array.from(document.querySelectorAll('a, div[role="tab"], div[role="button"], span'));
                for (var i = 0; i < els.length; i++) {
                    var t = (els[i].innerText || '').trim().toLowerCase();
                    if (t === 'discussion' || t === 'আলোচনা') {
                        els[i].click();
                        return 'CLICKED';
                    }
                }
                return 'NONE';
            })();
        """.trimIndent())
    }

    private suspend fun openGroupComposer(): Boolean {
        val js = """
            (function(){
                var keys = ['write something', 'কিছু লিখুন', 'create a public post', 'start a discussion', 'whats on your mind', "what's on your mind", 'মনে কী'];
                var els = Array.from(document.querySelectorAll('div[role="button"], button, textarea, span'));
                for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    var t = ((el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('placeholder') || '')).toLowerCase();
                    if (t.length > 0 && t.length < 90 && keys.some(function(k){ return t.indexOf(k) !== -1; })) {
                        var rect = el.getBoundingClientRect();
                        if (rect.width > 40 && rect.height > 14 && rect.top >= 0 && rect.top < window.innerHeight) {
                            el.scrollIntoView({block:'center'});
                            var r2 = el.getBoundingClientRect();
                            el.click();
                            return JSON.stringify({ok:true, x: r2.left + r2.width/2, y: r2.top + r2.height/2, vw: window.innerWidth, vh: window.innerHeight});
                        }
                    }
                }
                return JSON.stringify({ok:false});
            })();
        """.trimIndent()
        val res = evalJs(js)
        return try {
            val o = JSONObject(res)
            if (o.optBoolean("ok", false)) {
                // Reinforce with real human touch gesture if Accessibility is active!
                tapWebViewPoint(o.optDouble("x"), o.optDouble("y"), o.optDouble("vw"), o.optDouble("vh"))
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun triggerComposerPhotoInput() {
        evalJs("""
            (function(){
                var inp = document.querySelector('input[type="file"]');
                if (inp) { inp.click(); return 'INPUT'; }
                var els = Array.from(document.querySelectorAll('div[role="button"], button, span'));
                for (var i = 0; i < els.length; i++) {
                    var t = ((els[i].innerText || '') + ' ' + (els[i].getAttribute('aria-label') || '')).toLowerCase();
                    if (t.indexOf('photo') !== -1 || t.indexOf('ফটো') !== -1 || t.indexOf('ছবি') !== -1) {
                        els[i].click();
                        return 'BTN';
                    }
                }
                return 'NONE';
            })();
        """.trimIndent())
    }

    private suspend fun injectComposerText(text: String): Boolean {
        // Also put in clipboard as safety fallback
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("hym_fb_post", text))
        } catch (_: Exception) {
        }

        val quoted = JSONObject.quote(text)
        val js = """
            (function(){
                var txt = $quoted;
                var ta = document.querySelector('textarea:not([disabled])') || document.querySelector('div[contenteditable="true"]');
                if (!ta) return 'NONE';
                ta.focus();
                if (ta.tagName && ta.tagName.toLowerCase() === 'textarea') {
                    var proto = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
                    if (proto && proto.set) { proto.set.call(ta, txt); } else { ta.value = txt; }
                    ta.dispatchEvent(new Event('input', {bubbles: true}));
                    ta.dispatchEvent(new Event('change', {bubbles: true}));
                    return 'OK_TA';
                } else {
                    try {
                        document.execCommand('selectAll', false, null);
                        document.execCommand('insertText', false, txt);
                    } catch(e) {
                        ta.innerText = txt;
                    }
                    ta.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'insertText', data: txt}));
                    return 'OK_CE';
                }
            })();
        """.trimIndent()
        val res = evalJs(js)
        return res.startsWith("OK")
    }

    private suspend fun clickPublishPostButton(): Boolean {
        val js = """
            (function(){
                var btns = Array.from(document.querySelectorAll('button, div[role="button"]'));
                for (var i = btns.length - 1; i >= 0; i--) {
                    var b = btns[i];
                    var t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                    if (t === 'post' || t === 'পোস্ট' || t === 'পোস্ট করুন' || t === 'submit') {
                        var r = b.getBoundingClientRect();
                        if (r.width > 30 && r.height > 18) {
                            b.click();
                            return JSON.stringify({ok:true, x: r.left + r.width/2, y: r.top + r.height/2, vw: window.innerWidth, vh: window.innerHeight});
                        }
                    }
                }
                return JSON.stringify({ok:false});
            })();
        """.trimIndent()
        val res = evalJs(js)
        return try {
            val o = JSONObject(res)
            o.optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun detectPendingApprovalNote(): String {
        val res = evalJs("""
            (function(){
                var t = (document.body && document.body.innerText || '').toLowerCase();
                if (t.indexOf('pending') !== -1 || t.indexOf('admin approval') !== -1 || t.indexOf('অ্যাডমিনের অনুমোদন') !== -1) return 'Pending Admin Approval';
                return 'Published';
            })();
        """.trimIndent())
        return res.ifBlank { "Published" }
    }

    private fun tapWebViewPoint(cssX: Double, cssY: Double, vw: Double, vh: Double) {
        val svc = HymAccessibilityService.instance ?: return
        if (vw <= 1.0 || vh <= 1.0) return
        val loc = IntArray(2)
        webView.getLocationOnScreen(loc)
        val screenX = loc[0] + ((cssX / vw) * webView.width).toFloat()
        val screenY = loc[1] + ((cssY / vh) * webView.height).toFloat()
        svc.tapAbsolute(screenX, screenY)
    }

    private suspend fun loadAndWait(url: String) {
        pageLoadedFlag = false
        webView.loadUrl(url)
        for (i in 1..40) {
            delay(250)
            if (pageLoadedFlag) break
        }
    }

    private suspend fun evalJs(script: String): String = suspendCancellableCoroutine { cont ->
        webView.evaluateJavascript(script) { raw ->
            val cleaned = decodeJsString(raw)
            if (cont.isActive) cont.resume(cleaned)
        }
    }

    private fun decodeJsString(raw: String?): String {
        if (raw == null || raw == "null" || raw == "undefined") return ""
        return try {
            JSONObject("{\"v\":$raw}").optString("v", "")
        } catch (_: Exception) {
            raw.trim('"')
        }
    }

    private suspend fun waitWhilePaused() {
        while (isPaused) {
            delay(300)
        }
    }

    private fun updateProgress(msg: String) {
        tvCampaignProgress.text = msg
        tvFbStatus.text = msg
    }

    private fun showKillSwitchAlert(reason: String) {
        AlertDialog.Builder(this)
            .setTitle("🛡️ Safety Kill-Switch Triggered!")
            .setMessage("তোমার আইডি নিরাপদ রাখতে ব্যাচ সাথে সাথে থামানো হয়েছে।\n\nকারণ: $reason")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun stopRunner(toastMsg: String) {
        isPaused = false
        runnerJob?.cancel()
        runnerJob = null
        campaignBanner.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        HymForegroundService.stopGuard(this)
        if (toastMsg.isNotBlank()) {
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        stopRunner("")
        scope.cancel()
        super.onDestroy()
    }
}
