package com.clestial.keyboard

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.clestial.keyboard.math.AiRouterClient

/**
 * Halaman Pengaturan: informasi aplikasi dan pengaturan dinamis Base URL, API Key,
 * serta Model AI (9router / OpenAI / Groq / OpenRouter).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var etBaseUrl: EditText
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var tvAiStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_settings)
        applySystemBars()

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        val version = (try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            null
        }) ?: "1.0.0"
        val tvVersion = findViewById<TextView>(R.id.aboutVersion)
        tvVersion.text = getString(R.string.version_fmt, version)

        // Trigger Rahasia: 7x tap dalam 3 detik untuk membuka Hidden Admin Panel
        var versionTapCount = 0
        var versionFirstTapTime = 0L
        tvVersion.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - versionFirstTapTime > 3000) {
                versionTapCount = 1
                versionFirstTapTime = now
            } else {
                versionTapCount++
            }

            if (versionTapCount in 4..6) {
                Toast.makeText(this, "${7 - versionTapCount} langkah lagi menuju mode Admin", Toast.LENGTH_SHORT).show()
            } else if (versionTapCount >= 7) {
                versionTapCount = 0
                versionFirstTapTime = 0L
                Toast.makeText(this, "Akses Admin Terbuka!", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, AdminPanelActivity::class.java))
            }
        }

        etBaseUrl = findViewById(R.id.etSettingsBaseUrl)
        etApiKey = findViewById(R.id.etSettingsApiKey)
        etModel = findViewById(R.id.etSettingsModel)
        tvAiStatus = findViewById(R.id.tvSettingsAiStatus)

        syncAiFields()

        findViewById<View>(R.id.btnSettingsSaveAi).setOnClickListener {
            saveCurrentInputs(showToast = true)
        }

        findViewById<View>(R.id.btnSettingsResetAi).setOnClickListener {
            prefs.chatGptEndpoint = Prefs.DEFAULT_CHATGPT_ENDPOINT
            prefs.chatGptApiKey = ""
            prefs.chatGptModel = Prefs.DEFAULT_CHATGPT_MODEL
            syncAiFields()
            Toast.makeText(this, "Konfigurasi AI direset ke default.", Toast.LENGTH_SHORT).show()
        }

        val btnTest = findViewById<View>(R.id.btnSettingsTestAi)
        btnTest.setOnClickListener {
            if (!saveCurrentInputs(showToast = false)) return@setOnClickListener
            val modelsUrl = AiRouterClient.resolveModelsEndpoint(prefs.chatGptEndpoint)
            tvAiStatus.text = "Menguji koneksi ke $modelsUrl..."
            btnTest.isEnabled = false
            AiRouterClient.testConnection(prefs) { res ->
                btnTest.isEnabled = true
                tvAiStatus.text = res.message
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::prefs.isInitialized) {
            syncAiFields()
        }
    }

    private fun saveCurrentInputs(showToast: Boolean): Boolean {
        val rawUrl = etBaseUrl.text.toString().trim()
        val rawKey = etApiKey.text.toString().trim()
        val rawModel = etModel.text.toString().trim()
        if (rawUrl.isNotEmpty() && AiRouterClient.normalizeBaseUrl(rawUrl) == null) {
            Toast.makeText(this, "Base URL harus diawali http:// atau https://", Toast.LENGTH_SHORT).show()
            return false
        }
        val saved = AiRouterClient.saveDynamicConfig(prefs, rawUrl, rawKey, rawModel)
        syncAiFields()
        if (showToast) {
            Toast.makeText(this, saved.message, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun syncAiFields() {
        etBaseUrl.setText(prefs.chatGptEndpoint)
        etApiKey.setText(prefs.chatGptApiKey)
        etModel.setText(prefs.chatGptModel)
        val resolvedChat = AiRouterClient.resolveChatCompletionsEndpoint(prefs.chatGptEndpoint)
        val effKey = AiRouterClient.resolveEffectiveApiKey(prefs)
        val keyLabel = if (prefs.chatGptApiKey.isBlank() && effKey.isNotBlank()) "JWT Lisensi (${AiRouterClient.maskKey(effKey)})" else AiRouterClient.maskKey(effKey)
        tvAiStatus.text = "Endpoint aktif: $resolvedChat\nKey: $keyLabel • Model: ${prefs.chatGptModel}"
    }
}
