package com.clestial.keyboard

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.clestial.keyboard.floating.FloatingMenuManager
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

class LicenseActivity : AppCompatActivity() {

    private lateinit var etSubscriptionKey: EditText
    private lateinit var btnActivate: AppCompatButton
    private lateinit var progressBar: ProgressBar
    private lateinit var tvDeviceId: TextView

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Cek jika JWT Token valid sudah tersimpan di EncryptedSharedPreferences
        val existingToken = getSavedJwtToken()
        if (!existingToken.isNullOrEmpty()) {
            Prefs(this).licenseJwtToken = existingToken
            openMainActivity()
            return
        }

        setContentView(R.layout.activity_license)
        applySystemBars()

        findViewById<ImageView>(R.id.licenseBannerImage)?.let {
            loadLoopingWebp(it, R.drawable.animation, startNow = true)
        }
        findViewById<View>(R.id.tvLicenseLogo)?.attachAdminSecretTap(showCountdownToast = true)

        etSubscriptionKey = findViewById(R.id.etSubscriptionKey)
        btnActivate = findViewById(R.id.btnActivate)
        progressBar = findViewById(R.id.progressBar)
        tvDeviceId = findViewById(R.id.tvDeviceId)

        // Ambil Device ID (ANDROID_ID)
        val deviceId = retrieveAndroidId()
        tvDeviceId.text = deviceId

        btnActivate.setOnClickListener {
            val licenseKey = etSubscriptionKey.text.toString().trim()
            if (licenseKey.isEmpty()) {
                Toast.makeText(this, "Kunci langganan tidak boleh kosong.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            activateLicense(licenseKey, deviceId)
        }
    }

    private fun retrieveAndroidId(): String {
        return Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "UNKNOWN_DEVICE"
    }

    private fun activateLicense(licenseKey: String, deviceId: String) {
        setLoading(true)

        val jsonPayload = JSONObject().apply {
            put("licenseKey", licenseKey)
            put("deviceId", deviceId)
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = jsonPayload.toRequestBody(mediaType)
        val request = Request.Builder()
            .url("https://celestial-api.lammaganteng.workers.dev/login")
            .post(requestBody)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    setLoading(false)
                    Toast.makeText(
                        this@LicenseActivity,
                        "Gagal terhubung ke server lisensi: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                runOnUiThread {
                    setLoading(false)

                    when (statusCode) {
                        200 -> {
                            var jwtToken = ""
                            try {
                                val json = JSONObject(responseBody)
                                jwtToken = json.optString("token", json.optString("jwt", responseBody))
                            } catch (_: Exception) {
                                jwtToken = responseBody
                            }
                            saveJwtToken(jwtToken)
                            Toast.makeText(this@LicenseActivity, "Aktivasi berhasil!", Toast.LENGTH_SHORT).show()
                            openMainActivity()
                        }
                        403 -> {
                            AlertDialog.Builder(this@LicenseActivity)
                                .setTitle("AKUN DITANGGUHKAN")
                                .setMessage("AKUN DITANGGUHKAN: Kunci langganan sudah terikat ke perangkat lain.")
                                .setCancelable(false)
                                .setPositiveButton("Keluar") { _, _ ->
                                    finishAffinity()
                                    exitProcess(0)
                                }
                                .show()
                        }
                        429 -> {
                            Toast.makeText(
                                this@LicenseActivity,
                                "Batas percobaan tercapai. Tunggu 1 jam.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        401 -> {
                            Toast.makeText(
                                this@LicenseActivity,
                                "Kunci langganan tidak valid.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> {
                            Toast.makeText(
                                this@LicenseActivity,
                                "Gagal aktivasi: HTTP $statusCode",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        })
    }

    private fun setLoading(isLoading: Boolean) {
        progressBar.visibility = if (isLoading) View.VISIBLE else View.GONE
        btnActivate.isEnabled = !isLoading
        etSubscriptionKey.isEnabled = !isLoading
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java)
        startActivity(intent)
        finish()
        val appCtx = applicationContext
        if (Prefs(appCtx).floatingEnabled && FloatingMenuManager.canDrawOverlays(appCtx)) {
            FloatingMenuManager.start(appCtx)
        }
    }

    private fun getEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(this)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            this,
            "enterprise_license_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun saveJwtToken(token: String) {
        Prefs(this).licenseJwtToken = token
        try {
            getEncryptedPrefs().edit().putString("jwt_token", token).apply()
        } catch (_: Exception) {
            getSharedPreferences("enterprise_license_fallback", Context.MODE_PRIVATE)
                .edit().putString("jwt_token", token).apply()
        }
    }

    private fun getSavedJwtToken(): String? {
        return try {
            getEncryptedPrefs().getString("jwt_token", null)
        } catch (_: Exception) {
            getSharedPreferences("enterprise_license_fallback", Context.MODE_PRIVATE)
                .getString("jwt_token", null)
        }
    }
}
