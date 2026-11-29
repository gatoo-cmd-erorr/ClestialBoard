package com.clestial.keyboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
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
import java.util.UUID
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
    private lateinit var btnGenerateLicense: AppCompatButton
    private lateinit var btnRefreshDevices: AppCompatButton
    private lateinit var pbAdminLoading: ProgressBar
    private lateinit var tvEmptyDevices: TextView
    private lateinit var rvAdminDevices: RecyclerView
    private lateinit var deviceAdapter: DeviceAdapter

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
        btnGenerateLicense = findViewById(R.id.btnGenerateLicense)
        btnRefreshDevices = findViewById(R.id.btnRefreshDevices)
        pbAdminLoading = findViewById(R.id.pbAdminLoading)
        tvEmptyDevices = findViewById(R.id.tvEmptyDevices)
        rvAdminDevices = findViewById(R.id.rvAdminDevices)

        setupRecyclerView()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        fetchDevices()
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
            val randomSuffix = UUID.randomUUID().toString().replace("-", "").take(6).uppercase()
            val newKey = if (etNewLicense.text.toString().trim().isNotEmpty()) {
                etNewLicense.text.toString().trim().uppercase()
            } else {
                "PRO-$randomSuffix"
            }
            etNewLicense.setText(newKey)

            // Salin ke clipboard otomatis
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText("License Key", newKey)
            clipboard?.setPrimaryClip(clip)

            registerNewLicense(newKey)
        }

        btnRefreshDevices.setOnClickListener {
            fetchDevices()
        }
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
                            if (responseBody.trim().startsWith("[")) {
                                val jsonArr = JSONArray(responseBody)
                                for (i in 0 until jsonArr.length()) {
                                    val obj = jsonArr.getJSONObject(i)
                                    val key = obj.optString("licenseKey", "-")
                                    val dev = obj.optString("deviceId", "-")
                                    val status = obj.optString("status", "TERIKAT")
                                    items.add(DeviceBinding(key, dev, status))
                                }
                            } else if (responseBody.trim().startsWith("{")) {
                                val rootObj = JSONObject(responseBody)
                                val devArray = rootObj.optJSONArray("devices")
                                if (devArray != null) {
                                    for (i in 0 until devArray.length()) {
                                        val obj = devArray.getJSONObject(i)
                                        val key = obj.optString("licenseKey", "-")
                                        val dev = obj.optString("deviceId", "-")
                                        val status = obj.optString("status", "TERIKAT")
                                        items.add(DeviceBinding(key, dev, status))
                                    }
                                }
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

    /**
     * Daftarkan lisensi baru ke backend
     */
    private fun registerNewLicense(licenseKey: String) {
        val jsonPayload = JSONObject().apply {
            put("licenseKey", licenseKey)
            put("adminPassword", ADMIN_PASSWORD)
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = jsonPayload.toRequestBody(mediaType)

        val request = Request.Builder()
            .url("$BASE_ADMIN_URL/admin/add-key")
            .header("Authorization", "Bearer $ADMIN_AUTH_TOKEN")
            .header("User-Agent", "ClestialAdmin/1.0")
            .post(requestBody)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    Toast.makeText(this@AdminPanelActivity, "Lisensi disalin ke clipboard: $licenseKey (offline)", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                runOnUiThread {
                    if (response.isSuccessful) {
                        Toast.makeText(this@AdminPanelActivity, "Lisensi $licenseKey berhasil didaftarkan & disalin!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@AdminPanelActivity, "Lisensi disalin: $licenseKey", Toast.LENGTH_SHORT).show()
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
