package com.hym.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CONTACTS = 101
        private const val REQ_NOTIF = 102
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var tvEngineStatus: TextView
    private lateinit var btnOtaUpdate: TextView
    private lateinit var tvContactsBadge: TextView
    private lateinit var tvBatteryBadge: TextView
    private lateinit var etGoal: EditText
    private lateinit var btnLaunch: TextView
    private lateinit var btnStop: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var tvSettingsArrow: TextView
    private lateinit var etGroqKeys: EditText
    private lateinit var etGeminiKeys: EditText
    private lateinit var etOrKeys: EditText
    private lateinit var etMaxSteps: EditText
    private lateinit var cbVision: CheckBox
    private lateinit var cbSmartFirst: CheckBox
    private lateinit var tvLogs: TextView

    private var pendingRelease: OtaRelease? = null
    private var isDownloadingOta = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        btnOtaUpdate = findViewById(R.id.btnOtaUpdate)
        tvContactsBadge = findViewById(R.id.tvContactsBadge)
        tvBatteryBadge = findViewById(R.id.tvBatteryBadge)
        etGoal = findViewById(R.id.etGoal)
        btnLaunch = findViewById(R.id.btnLaunch)
        btnStop = findViewById(R.id.btnStop)
        settingsPanel = findViewById(R.id.settingsPanel)
        tvSettingsArrow = findViewById(R.id.tvSettingsArrow)
        etGroqKeys = findViewById(R.id.etGroqKeys)
        etGeminiKeys = findViewById(R.id.etGeminiKeys)
        etOrKeys = findViewById(R.id.etOrKeys)
        etMaxSteps = findViewById(R.id.etMaxSteps)
        cbVision = findViewById(R.id.cbVision)
        cbSmartFirst = findViewById(R.id.cbSmartFirst)
        tvLogs = findViewById(R.id.tvLogs)

        loadSettingsIntoUi()
        if (!ConfigStore.hasAnyKey(this)) {
            setSettingsVisible(true)
        }

        tvEngineStatus.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Turn ON 'HYM AI Engine'", Toast.LENGTH_LONG).show()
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
                    Toast.makeText(this@MainActivity, "Allow 'Install unknown apps' for HYM AI if prompted, then tap again.", Toast.LENGTH_LONG).show()
                }
            }
        }

        findViewById<TextView>(R.id.btnCheckOta).setOnClickListener {
            Toast.makeText(this, "Checking GitHub Releases...", Toast.LENGTH_SHORT).show()
            checkUpdates(manual = true)
        }

        tvContactsBadge.setOnClickListener {
            if (!hasContactsPermission()) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            } else {
                Toast.makeText(this, "Contacts Tool is READY", Toast.LENGTH_SHORT).show()
            }
        }

        tvBatteryBadge.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                Toast.makeText(this, "Set HYM AI to 'No restrictions' / 'Don't optimize'", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        findViewById<LinearLayout>(R.id.btnToggleSettings).setOnClickListener {
            setSettingsVisible(settingsPanel.visibility != View.VISIBLE)
        }

        findViewById<TextView>(R.id.btnSaveConfig).setOnClickListener {
            val steps = etMaxSteps.text.toString().toIntOrNull() ?: 25
            ConfigStore.save(
                this,
                etGroqKeys.text.toString(),
                etGeminiKeys.text.toString(),
                etOrKeys.text.toString(),
                steps,
                cbVision.isChecked,
                cbSmartFirst.isChecked
            )
            val total = ConfigStore.getGroqKeys(this).size +
                ConfigStore.getGeminiKeys(this).size +
                ConfigStore.getOrKeys(this).size
            Toast.makeText(this, "Saved! Active API Keys: $total", Toast.LENGTH_SHORT).show()
            ConfigStore.log("Saved -> Gem:${ConfigStore.getGeminiKeys(this).size} | Groq:${ConfigStore.getGroqKeys(this).size} | OR:${ConfigStore.getOrKeys(this).size}")
            setSettingsVisible(false)
        }

        btnLaunch.setOnClickListener {
            val goal = etGoal.text.toString().trim()
            if (goal.isEmpty()) {
                Toast.makeText(this, "Write a command first!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ConfigStore.hasAnyKey(this)) {
                setSettingsVisible(true)
                Toast.makeText(this, "Add at least 1 free API Key first!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val svc = HymAccessibilityService.instance
            if (svc == null) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "Enable 'HYM AI Engine' in Accessibility first!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
            AgentEngine.startGoal(svc, goal)
            moveTaskToBack(true)
        }

        btnStop.setOnClickListener {
            AgentEngine.stop(HymAccessibilityService.instance)
            Toast.makeText(this, "HYM AI Stopped", Toast.LENGTH_SHORT).show()
        }

        findViewById<TextView>(R.id.btnClearLogs).setOnClickListener {
            ConfigStore.clearLogs()
        }

        checkUpdates(manual = false)
    }

    private fun checkUpdates(manual: Boolean) {
        uiScope.launch {
            val rel = UpdateChecker.checkLatest(this@MainActivity)
            if (rel != null) {
                pendingRelease = rel
                btnOtaUpdate.text = "⬇ UPDATE AVAILABLE (${rel.tag} • ${rel.sizeMb}) — TAP TO INSTALL"
                btnOtaUpdate.visibility = View.VISIBLE
                ConfigStore.log("[OTA] New build ready: ${rel.tag}")
            } else if (manual) {
                Toast.makeText(this@MainActivity, "You are on the latest version!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBadges()
        ConfigStore.setLogListener { text -> tvLogs.text = text }
    }

    override fun onPause() {
        ConfigStore.setLogListener(null)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshBadges()
    }

    private fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshBadges() {
        val ready = HymAccessibilityService.instance != null
        tvEngineStatus.text = if (ready) "● ENGINE READY" else "● ENABLE ENGINE"
        tvEngineStatus.setTextColor(
            ContextCompat.getColor(this, if (ready) R.color.neon_green else R.color.neon_red)
        )

        val contactsOk = hasContactsPermission()
        tvContactsBadge.text = if (contactsOk) "● CONTACTS: READY" else "● CONTACTS: ALLOW"
        tvContactsBadge.setTextColor(
            ContextCompat.getColor(this, if (contactsOk) R.color.neon_green else R.color.neon_yellow)
        )

        val batOk = isBatteryUnrestricted()
        tvBatteryBadge.text = if (batOk) "● ANTI-KILL: ON" else "● ANTI-KILL: FIX"
        tvBatteryBadge.setTextColor(
            ContextCompat.getColor(this, if (batOk) R.color.neon_green else R.color.neon_yellow)
        )
    }

    private fun loadSettingsIntoUi() {
        etGroqKeys.setText(ConfigStore.getGroqRaw(this))
        etGeminiKeys.setText(ConfigStore.getGeminiRaw(this))
        etOrKeys.setText(ConfigStore.getOrRaw(this))
        etMaxSteps.setText(ConfigStore.getMaxSteps(this).toString())
        cbVision.isChecked = ConfigStore.isVisionEnabled(this)
        cbSmartFirst.isChecked = ConfigStore.isSmartFirst(this)
    }

    private fun setSettingsVisible(show: Boolean) {
        settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
        tvSettingsArrow.text = if (show) "HIDE ▲" else "SHOW ▼"
    }
}
