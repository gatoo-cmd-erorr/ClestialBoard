package com.clestial.keyboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Hidden Admin Panel untuk manajemen lisensi enterprise dan device binding.
 */
class AdminPanelActivity : AppCompatActivity() {

    companion object {
        private const val BASE_ADMIN_URL = "https://celestial-api.lammaganteng.workers.dev"
        private const val ADMIN_AUTH_TOKEN = "CELESTIAL-ADMIN-2026"
        private const val ADMIN_PASSWORD = "CELESTIAL-ADMIN-2026"
    }

    private lateinit var etNewLicense: EditText
    private lateinit var spinnerDuration: Spinner
    private lateinit var spinnerMaxDevices: Spinner
    private lateinit var btnGenerateLicense: AppCompatButton
    private lateinit var btnRefreshDevices: AppCompatButton
    private lateinit var pbAdminLoading: ProgressBar
    private lateinit var tvEmptyDevices: TextView
    private lateinit var rvAdminDevices: RecyclerView
    private lateinit var deviceAdapter: DeviceAdapter

    private val durationOptions = listOf(
        "1 Hari" to 1,
        "30 Hari" to 30,
        "365 Hari" to 365,
        "Lifetime" to 0
    )

    private val maxDeviceOptions = listOf(
        "1 HP" to 1,
        "2 HP" to 2,
        "3 HP" to 3
    )

    private val devicesList = mutableListOf<DeviceBinding>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_admin_panel)
        applySystemBars()

        findViewById<ImageButton>(R.id.btnAdminBack).setOnClickListener { finish() }

        etNewLicense = findViewById(R.id.etNewLicense)
        spinnerDuration = findViewById(R.id.spinnerDuration)
        spinnerMaxDevices = findViewById(R.id.spinnerMaxDevices)
        btnGenerateLicense = findViewById(R.id.btnGenerateLicense)
        btnRefreshDevices = findViewById(R.id.btnRefreshDevices)
        pbAdminLoading = findViewById(R.id.pbAdminLoading)
        tvEmptyDevices = findViewById(R.id.tvEmptyDevices)
        rvAdminDevices = findViewById(R.id.rvAdminDevices)

        setupSpinners()
        setupRecyclerView()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        fetchDevices()
    }

    private fun setupSpinners() {
        val durationAdapter = ArrayAdapter(
            this,
            R.layout.item_admin_spinner,
            durationOptions.map { it.first }
        ).apply {
            setDropDownViewResource(R.layout.item_admin_spinner_dropdown)
        }
        spinnerDuration.adapter = durationAdapter
        spinnerDuration.setSelection(1) // Default: 30 Hari

        val maxDeviceAdapter = ArrayAdapter(
            this,
            R.layout.item_admin_spinner,
            maxDeviceOptions.map { it.first }
        ).apply {
            setDropDownViewResource(R.layout.item_admin_spinner_dropdown)
        }
        spinnerMaxDevices.adapter = maxDeviceAdapter
        spinnerMaxDevices.setSelection(0) // Default: 1 HP
    }

    private fun setupRecyclerView() {
        deviceAdapter = DeviceAdapter(devicesList) { item ->
            confirmUnban(item.licenseKey)
        }
        rvAdminDevices.layoutManager = LinearLayoutManager(this)
        rvAdminDevices.adapter = deviceAdapter
    }

    private fun setupListeners() {
        btnGenerateLicense.setOnClickListener {
            val customKey = etNewLicense.text.toString().trim().uppercase()
            val (durationLabel, durationDays) = durationOptions.getOrElse(spinnerDuration.selectedItemPosition) {
                "30 Hari" to 30
            }
            val (maxDevicesLabel, maxDevices) = maxDeviceOptions.getOrElse(spinnerMaxDevices.selectedItemPosition) {
                "1 HP" to 1
            }

            generateLicenseOnServer(
                customKey = customKey,
                durationDays = durationDays,
                durationLabel = durationLabel,
                maxDevices = maxDevices,
                maxDevicesLabel = maxDevicesLabel
            )
        }

        btnRefreshDevices.setOnClickListener {
            fetchDevices()
        }
    }

    /**
     * Mengirim permintaan generate lisensi baru ke POST /admin/generate
     */
    private fun generateLicenseOnServer(
        customKey: String,
        durationDays: Int,
        durationLabel: String,
        maxDevices: Int,
        maxDevicesLabel: String
    ) {
        setLoading(true)
        btnGenerateLicense.isEnabled = false

        val jsonPayload = JSONObject().apply {
            put("plan", "premium")
            put("durationDays", durationDays)
            put("maxDevices", maxDevices)
            put("customKey", customKey)
            put("adminPassword", ADMIN_PASSWORD)
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = jsonPayload.toRequestBody(mediaType)

        val request = Request.Builder()
            .url("$BASE_ADMIN_URL/admin/generate")
            .header("Authorization", "Bearer $ADMIN_AUTH_TOKEN")
            .header("User-Agent", "ClestialAdmin/1.0")
            .post(requestBody)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    setLoading(false)
                    btnGenerateLicense.isEnabled = true
                    Toast.makeText(
                        this@AdminPanelActivity,
                        "Gagal generate lisensi: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                runOnUiThread {
                    setLoading(false)
                    btnGenerateLicense.isEnabled = true

                    if (statusCode == 200) {
                        try {
                            val obj = JSONObject(responseBody)
                            val generatedKey = obj.optString("licenseKey", customKey)
                            val plan = obj.optString("plan", "premium")
                            val expiresAt = obj.optLong("expiresAt", 0L)
                            val respMaxDevices = obj.optInt("maxDevices", maxDevices)

                            etNewLicense.setText(generatedKey)
                            copyToClipboard(generatedKey)

                            val expiryText = if (expiresAt <= 0L) {
                                "Lifetime (Selamanya)"
                            } else {
                                val fmt = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
                                "$durationLabel (s/d ${fmt.format(Date(expiresAt))})"
                            }

                            Toast.makeText(
                                this@AdminPanelActivity,
                                "Lisensi dibuat & disalin: $generatedKey",
                                Toast.LENGTH_LONG
                            ).show()

                            AlertDialog.Builder(this@AdminPanelActivity)
                                .setTitle("Lisensi Berhasil Dibuat")
                                .setMessage(
                                    "Key: $generatedKey\n" +
                                        "Plan: ${plan.uppercase(Locale.ROOT)}\n" +
                                        "Durasi: $expiryText\n" +
                                        "Limit: $respMaxDevices HP ($maxDevicesLabel)\n\n" +
                                        "Kunci sudah otomatis disalin ke Clipboard."
                                )
                                .setPositiveButton("Salin Key") { _, _ ->
                                    copyToClipboard(generatedKey)
                                    Toast.makeText(
                                        this@AdminPanelActivity,
                                        "Disalin: $generatedKey",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                .setNegativeButton("Tutup", null)
                                .show()
                        } catch (e: Exception) {
                            Toast.makeText(
                                this@AdminPanelActivity,
                                "Error parsing respons generate: ${e.message}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        Toast.makeText(
                            this@AdminPanelActivity,
                            "Gagal generate (HTTP $statusCode): $responseBody",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        })
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = ClipData.newPlainText("License Key", text)
        clipboard?.setPrimaryClip(clip)
    }

    /**
     * Mengambil daftar device aktif dari Cloudflare Worker
     */
    fun fetchDevices() {
        setLoading(true)

        val request = Request.Builder()
            .url("$BASE_ADMIN_URL/admin/devices")
            .header("Authorization", "Bearer $ADMIN_AUTH_TOKEN")
            .header("User-Agent", "ClestialAdmin/1.0")
            .get()
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    setLoading(false)
                    Toast.makeText(this@AdminPanelActivity, "Gagal koneksi: ${e.message}", Toast.LENGTH_SHORT).show()
                    updateEmptyState()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                runOnUiThread {
                    setLoading(false)
                    if (statusCode == 200) {
                        try {
                            val items = mutableListOf<DeviceBinding>()
                            val jsonArr = if (responseBody.trim().startsWith("[")) {
                                JSONArray(responseBody)
                            } else if (responseBody.trim().startsWith("{")) {
                                JSONObject(responseBody).optJSONArray("devices") ?: JSONArray()
                            } else {
                                JSONArray()
                            }

                            for (i in 0 until jsonArr.length()) {
                                val obj = jsonArr.getJSONObject(i)
                                val key = obj.optString("licenseKey", "-")
                                val dev = obj.optString("deviceId", "-")
                                val status = obj.optString("status", "TERIKAT")
                                items.add(DeviceBinding(key, dev, status))
                            }

                            devicesList.clear()
                            devicesList.addAll(items)
                            deviceAdapter.notifyDataSetChanged()
                            updateEmptyState()
                        } catch (e: Exception) {
                            Toast.makeText(this@AdminPanelActivity, "Error parsing data: ${e.message}", Toast.LENGTH_SHORT).show()
                            updateEmptyState()
                        }
                    } else {
                        Toast.makeText(this@AdminPanelActivity, "HTTP $statusCode: $responseBody", Toast.LENGTH_SHORT).show()
                        updateEmptyState()
                    }
                }
            }
        })
    }

    private fun confirmUnban(licenseKey: String) {
        AlertDialog.Builder(this)
            .setTitle("Konfirmasi Unban")
            .setMessage("Lepaskan ikatan perangkat untuk lisensi $licenseKey? Perangkat baru nantinya dapat mengaktifkan lisensi ini.")
            .setPositiveButton("Unban") { _, _ ->
                executeUnban(licenseKey)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /**
     * Unban lisensi dengan menembak POST /admin/unban
     */
    private fun executeUnban(licenseKey: String) {
        setLoading(true)

        val jsonPayload = JSONObject().apply {
            put("licenseKey", licenseKey)
            put("adminPassword", ADMIN_PASSWORD)
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = jsonPayload.toRequestBody(mediaType)

        val request = Request.Builder()
            .url("$BASE_ADMIN_URL/admin/unban")
            .header("Authorization", "Bearer $ADMIN_AUTH_TOKEN")
            .header("User-Agent", "ClestialAdmin/1.0")
            .post(requestBody)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    setLoading(false)
                    Toast.makeText(this@AdminPanelActivity, "Gagal unban: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                runOnUiThread {
                    setLoading(false)
                    if (statusCode == 200) {
                        Toast.makeText(this@AdminPanelActivity, "Lisensi $licenseKey berhasil di-unban!", Toast.LENGTH_SHORT).show()
                        fetchDevices()
                    } else {
                        Toast.makeText(this@AdminPanelActivity, "Gagal unban (HTTP $statusCode): $responseBody", Toast.LENGTH_LONG).show()
                    }
                }
            }
        })
    }

    private fun setLoading(loading: Boolean) {
        pbAdminLoading.visibility = if (loading) View.VISIBLE else View.GONE
        btnRefreshDevices.isEnabled = !loading
    }

    private fun updateEmptyState() {
        tvEmptyDevices.visibility = if (devicesList.isEmpty()) View.VISIBLE else View.GONE
    }

    data class DeviceBinding(
        val licenseKey: String,
        val deviceId: String,
        val status: String
    )

    class DeviceAdapter(
        private val items: List<DeviceBinding>,
        private val onUnbanClicked: (DeviceBinding) -> Unit
    ) : RecyclerView.Adapter<DeviceAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvLicenseKey: TextView = view.findViewById(R.id.tvItemLicenseKey)
            val tvStatus: TextView = view.findViewById(R.id.tvItemStatus)
            val tvDeviceId: TextView = view.findViewById(R.id.tvItemDeviceId)
            val btnUnban: AppCompatButton = view.findViewById(R.id.btnUnbanItem)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_admin_device, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.tvLicenseKey.text = item.licenseKey
            holder.tvStatus.text = item.status
            holder.tvDeviceId.text = item.deviceId

            holder.btnUnban.setOnClickListener {
                onUnbanClicked(item)
            }
        }

        override fun getItemCount(): Int = items.size
    }
}
