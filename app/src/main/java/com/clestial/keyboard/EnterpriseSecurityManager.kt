package com.clestial.keyboard

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.StrictMode
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

class EnterpriseSecurityManager(private val context: Context) {

    companion object {
        /**
         * Hash SHA-256 sertifikat penandatangan APK resmi release.
         * Nilai ini diverifikasi saat runtime untuk mendeteksi repackaging/tampering.
         */
        const val originalHash = "93160F78009CFE5C09DE60ABE9A40F55C520CD63B24E055E99F799EEA622A3DA"
        const val EXPECTED_SIGNATURE_HASH = originalHash

        private const val FRIDA_PORT = 27042
        private const val FRIDA_PORT_HEX = "69A2" // 27042 dalam heksadesimal

        private val SU_PATHS = arrayOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su"
        )
    }

    /**
     * Memeriksa integritas biner APK dengan membandingkan hash SHA-256 signature APK saat ini
     * terhadap hash resmi yang telah ditentukan.
     * @return true jika signature cocok, false jika berbeda atau gagal diverifikasi.
     */
    fun isBinaryIntegrityValid(): Boolean {
        return try {
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val packageInfo = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                packageInfo.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                val packageInfo = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                packageInfo.signatures
            }

            if (signatures.isNullOrEmpty()) return false

            val md = MessageDigest.getInstance("SHA-256")
            val certBytes = signatures[0].toByteArray()
            val currentHash = md.digest(certBytes).joinToString("") { "%02X".format(it) }

            val cleanExpected = EXPECTED_SIGNATURE_HASH.replace(":", "").replace(" ", "").trim()
            currentHash.equals(cleanExpected, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Memeriksa kepatuhan keamanan perangkat:
     * - Keberadaan binary 'su' (indikasi rooting)
     * - Status port Frida server 27042 (indikasi hooking / instrumentasi dinamis)
     * @return true jika perangkat bersih dan patuh, false jika terdeteksi root atau Frida aktif.
     */
    fun isDeviceCompliant(): Boolean {
        if (isRootBinaryPresent()) {
            return false
        }
        if (isFridaPortOpen()) {
            return false
        }
        return true
    }

    private fun isRootBinaryPresent(): Boolean {
        for (path in SU_PATHS) {
            if (File(path).exists()) {
                return true
            }
        }

        // Cek direktori di PATH environment
        try {
            val pathEnv = System.getenv("PATH")
            if (!pathEnv.isNullOrEmpty()) {
                for (dir in pathEnv.split(":")) {
                    if (File(dir, "su").exists()) {
                        return true
                    }
                }
            }
        } catch (_: Exception) {}

        return false
    }

    private fun isFridaPortOpen(): Boolean {
        // 1. Cek tabel koneksi kernel /proc/net/tcp dan /proc/net/tcp6 untuk port 27042 (0x69A2)
        try {
            val netFiles = listOf("/proc/net/tcp", "/proc/net/tcp6")
            for (filePath in netFiles) {
                val file = File(filePath)
                if (file.exists() && file.canRead()) {
                    val lines = file.readLines()
                    for (line in lines) {
                        if (line.contains(":$FRIDA_PORT_HEX", ignoreCase = true)) {
                            return true
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Direct probe port lokal 27042 dengan izin StrictMode sementara
        var isOpen = false
        val originalPolicy = StrictMode.getThreadPolicy()
        try {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().permitAll().build())
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", FRIDA_PORT), 200)
                isOpen = true
            }
        } catch (_: Exception) {
            isOpen = false
        } finally {
            StrictMode.setThreadPolicy(originalPolicy)
        }

        return isOpen
    }
}
