package com.clestial.keyboard.math

import android.os.Handler
import android.os.Looper
import com.clestial.keyboard.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Klien AI untuk terhubung ke proxy tipis 9router (tanpa menyimpan API key di klien Android).
 * Menangani timeout, retry terbatas, rate limit sisi klien, dan validasi ketat output JSON
 * terhadap [MathRegistry] serta aturan validasi tiap modul.
 */
object AiRouterClient {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RETRIES = 0
    private const val RATE_WINDOW_MS = 60_000L
    private const val MAX_PER_MINUTE = 10

    val insecureTrustManager: X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    val insecureSslSocketFactory: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(insecureTrustManager), SecureRandom())
        }.socketFactory
    }

    val insecureHostnameVerifier: HostnameVerifier = HostnameVerifier { _, _ -> true }

    private fun openHttpConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = insecureSslSocketFactory
            conn.hostnameVerifier = insecureHostnameVerifier
        }
        return conn
    }

    const val FULLSCREEN_VISION_SCAN_PROMPT =
        "Baca soal dan paragraf panjang dari gambar full screen ini, abaikan tombol navigasi. Jawab soal dengan format [KUNCI] X"

    const val LONG_SCREEN_VISION_SCAN_PROMPT =
        "Baca seluruh soal dari gambar yang digabung ini. Jawab dengan format [KUNCI] X."

    const val FALLBACK_GPT_MODEL = "gpt-3.5-turbo"
    const val FALLBACK_BUSY_STATUS = "Model 9Router sedang sibuk. Mencoba fallback..."

    @Volatile
    var onFallbackNoticeListener: ((String) -> Unit)? = null

    /** Pastikan nama model combo valid (ganti model lama yang dihapus dengan combo aktif 9Router). */
    fun resolveComboModel(model: String?): String {
        val trimmed = model?.trim().orEmpty()
        if (trimmed.isEmpty() ||
            trimmed.equals("ag/gemini-3.8-flash-high", ignoreCase = true) ||
            trimmed.equals("antigravity/gemini-3.8-flash-high", ignoreCase = true) ||
            trimmed.equals("keyboard-clestial", ignoreCase = true)
        ) {
            return Prefs.DEFAULT_CHATGPT_MODEL
        }
        return trimmed
    }

    internal fun extractPayloadModel(jsonBody: String): String {
        return try {
            JSONObject(jsonBody).optString("model", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun replaceJsonModel(jsonBody: String, newModel: String): String {
        return try {
            JSONObject(jsonBody).apply {
                put("model", newModel)
            }.toString()
        } catch (_: Exception) {
            jsonBody
        }
    }

    data class ConfigSummary(
        val endpoint: String,
        val apiKey: String,
        val model: String,
        val message: String
    )

    data class ConnectionTestResult(
        val ok: Boolean,
        val endpoint: String = "",
        val models: List<String> = emptyList(),
        val message: String = ""
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val requestTimestamps = ArrayList<Long>()

    data class ParsedMathIntent(
        val ok: Boolean,
        val module: MathModule? = null,
        val inputs: Map<String, String> = emptyMap(),
        val previewResult: SolveResult? = null,
        val model: String = "",
        val error: String = ""
    )

    data class TextAiResult(
        val ok: Boolean,
        val text: String = "",
        val model: String = "",
        val error: String = ""
    )

    /** Cek dan catat rate limit lokal di UI thread. */
    @Synchronized
    private fun acquireRateSlot(): Boolean {
        val now = System.currentTimeMillis()
        requestTimestamps.removeAll { now - it >= RATE_WINDOW_MS }
        if (requestTimestamps.size >= MAX_PER_MINUTE) return false
        requestTimestamps.add(now)
        return true
    }

    /**
     * Validasi murni (dapat diuji unit tanpa jaringan & tanpa org.json Android):
     * Memastikan JSON memiliki skema {"modul": "...", "input": {...}},
     * modul ada di [MathRegistry], dan seluruh nilai input lolos validasi modul.
     */
    fun validateAiModuleJson(rawJson: String): ParsedMathIntent {
        val obj = extractJsonMap(rawJson)
            ?: return ParsedMathIntent(
                ok = false,
                error = "Respons AI bukan JSON yang valid. Silakan pilih modul dan isi angka secara manual."
            )

        val moduleId = (obj["modul"] as? String)?.trim().orEmpty()
        val module = MathRegistry.find(moduleId)
            ?: return ParsedMathIntent(
                ok = false,
                error = "Modul \"$moduleId\" tidak dikenali di registry. Silakan pilih modul secara manual."
            )

        @Suppress("UNCHECKED_CAST")
        val inputObj = obj["input"] as? Map<String, Any?>
            ?: return ParsedMathIntent(
                ok = false,
                error = "Data input dari AI tidak lengkap. Silakan isi angka secara manual."
            )

        val allowedKeys = module.fields.map { it.key }.toSet()
        val cleanInputs = LinkedHashMap<String, String>()
        for ((k, v) in inputObj) {
            if (k !in allowedKeys) continue
            if (v is Map<*, *> || v is List<*>) {
                return ParsedMathIntent(
                    ok = false,
                    error = "Format nilai \"$k\" dari AI tidak valid. Silakan isi manual."
                )
            }
            if (v != null) {
                cleanInputs[k] = v.toString().trim()
            }
        }

        // Jalankan validasi & solver kode untuk memastikan angka lolos seluruh aturan modul.
        val dryRun = module.solve(cleanInputs)
        if (!dryRun.ok) {
            return ParsedMathIntent(
                ok = false,
                error = "Tafsiran AI tidak lolos validasi modul (${module.name}): ${dryRun.error} Silakan isi secara manual."
            )
        }

        return ParsedMathIntent(
            ok = true,
            module = module,
            inputs = cleanInputs,
            previewResult = dryRun
        )
    }

    /** Parser JSON murni Kotlin agar unit test JVM bebas dari stub org.json Android. */
    private fun extractJsonMap(raw: String): Map<String, Any?>? {
        var s = raw.trim()
        val fenceMatch = Regex("```(?:json)?\\s*([\\s\\S]*?)\\s*```", RegexOption.IGNORE_CASE).find(s)
        if (fenceMatch != null) s = fenceMatch.groupValues[1].trim()
        var pos = s.indexOf('{')
        while (pos >= 0) {
            val parsed = tryParseJsonObjectAt(s, pos)
            if (parsed != null) return parsed
            pos = s.indexOf('{', pos + 1)
        }
        return null
    }

    private fun tryParseJsonObjectAt(src: String, startIndex: Int): Map<String, Any?>? {
        val p = JsonReader(src, startIndex)
        return try {
            p.readObject()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private class JsonReader(private val s: String, start: Int = 0) {
        private var i = start

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun expect(ch: Char) {
            skipWs()
            if (i >= s.length || s[i] != ch) throw IllegalArgumentException("Expected $ch")
            i++
        }

        private fun readValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("Unexpected EOF")
            return when (val ch = s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                '-', in '0'..'9' -> readNumberLexeme()
                else -> throw IllegalArgumentException("Unexpected char $ch")
            }
        }

        private fun expectLiteral(lit: String) {
            if (!s.startsWith(lit, i)) throw IllegalArgumentException("Expected $lit")
            i += lit.length
        }

        fun readObject(): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') throw IllegalArgumentException("Expected key")
                val key = readString()
                expect(':')
                out[key] = readValue()
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("Unterminated object")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("Bad object separator")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out.add(readValue())
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("Unterminated array")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> throw IllegalArgumentException("Bad array separator")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) throw IllegalArgumentException("Bad escape")
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) throw IllegalArgumentException("Bad unicode")
                            val code = s.substring(i, i + 4).toIntOrNull(16)
                                ?: throw IllegalArgumentException("Bad hex")
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> throw IllegalArgumentException("Bad escape $esc")
                    }
                } else if (c.code < 0x20) {
                    throw IllegalArgumentException("Control char in string")
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun readNumberLexeme(): String {
            val start = i
            if (s[i] == '-') i++
            if (i >= s.length || s[i] !in '0'..'9') throw IllegalArgumentException("Bad number")
            if (s[i] == '0') {
                i++
            } else {
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                if (i >= s.length || s[i] !in '0'..'9') throw IllegalArgumentException("Bad fraction")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') throw IllegalArgumentException("Bad exponent")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            return s.substring(start, i)
        }
    }

    /** Ekstrak objek JSON pertama dari teks (aman terhadap code fence ```json). */
    fun extractJsonObject(raw: String): JSONObject? {
        var s = raw.trim()
        val fenceMatch = Regex("```(?:json)?\\s*([\\s\\S]*?)\\s*```", RegexOption.IGNORE_CASE).find(s)
        if (fenceMatch != null) s = fenceMatch.groupValues[1].trim()
        val start = s.indexOf('{')
        val end = s.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(s.substring(start, end + 1))
        } catch (e: Exception) {
            null
        }
    }

    /** Langkah 1 & 2 alur soal cerita: AI memetakan soal ke JSON modul untuk dikonfirmasi pengguna. */
    fun parseStoryProblem(proxyBaseUrl: String, storyText: String, onDone: (ParsedMathIntent) -> Unit) {
        val cleanText = storyText.trim()
        if (cleanText.isEmpty()) {
            onDone(ParsedMathIntent(false, error = "Masukkan soal cerita terlebih dahulu."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(ParsedMathIntent(false, error = "Batas permintaan tercapai. Tunggu sebentar atau gunakan mode manual."))
            return
        }
        val base = sanitizeProxyUrl(proxyBaseUrl)
        if (base == null) {
            onDone(ParsedMathIntent(false, error = "URL proxy AI tidak valid."))
            return
        }

        executor.execute {
            val reqJson = JSONObject().put("text", cleanText.take(2000)).toString()
            val net = postWithRetry("$base/api/math/parse", reqJson)
            val result = if (!net.ok) {
                ParsedMathIntent(false, error = net.error)
            } else {
                val validated = validateAiModuleJson(net.text)
                validated.copy(model = extractModel(net.text))
            }
            mainHandler.post { onDone(result) }
        }
    }

    /** Langkah 5 alur soal cerita: AI menjelaskan langkah & jawaban yang sudah dihitung solver. */
    fun explainSolution(
        proxyBaseUrl: String,
        moduleId: String,
        storyText: String,
        solveResult: SolveResult,
        onDone: (TextAiResult) -> Unit
    ) {
        if (!acquireRateSlot()) {
            onDone(TextAiResult(false, error = "Batas permintaan tercapai."))
            return
        }
        val base = sanitizeProxyUrl(proxyBaseUrl)
        if (base == null) {
            onDone(TextAiResult(false, error = "URL proxy AI tidak valid."))
            return
        }

        executor.execute {
            val reqJson = JSONObject()
                .put("modul", moduleId)
                .put("soal", storyText.take(2000))
                .put("steps", JSONArray(solveResult.steps))
                .put("answer", solveResult.answer)
                .put("check", solveResult.check)
                .toString()
            val net = postWithRetry("$base/api/math/explain", reqJson)
            val out = if (!net.ok) {
                net
            } else {
                try {
                    val obj = JSONObject(net.text)
                    TextAiResult(
                        ok = obj.optBoolean("ok", false),
                        text = obj.optString("explanation", ""),
                        model = obj.optString("model", ""),
                        error = obj.optString("error", "Penjelasan AI kosong.")
                    )
                } catch (e: Exception) {
                    TextAiResult(false, error = "Format respons penjelasan tidak valid.")
                }
            }
            mainHandler.post { onDone(out) }
        }
    }

    /** Tanya AI dengan preferensi pengguna (prioritas: ChatGPT akun/key, fallback: 9router). */
    fun normalizeBaseUrl(rawUrl: String): String? = sanitizeProxyUrl(rawUrl)

    fun resolveChatCompletionsEndpoint(rawUrl: String): String {
        val clean = sanitizeProxyUrl(rawUrl) ?: return Prefs.DEFAULT_CHATGPT_ENDPOINT
        return when {
            clean.endsWith("/v1/chat/completions") -> clean
            clean.endsWith("/chat/completions") -> clean
            clean.endsWith("/v1") -> "$clean/chat/completions"
            else -> "$clean/v1/chat/completions"
        }
    }

    fun resolveModelsEndpoint(rawUrl: String): String {
        val clean = sanitizeProxyUrl(rawUrl) ?: return "https://api.openai.com/v1/models"
        return when {
            clean.endsWith("/chat/completions") -> clean.removeSuffix("/chat/completions") + "/models"
            clean.endsWith("/v1") -> "$clean/models"
            else -> "$clean/v1/models"
        }
    }

    fun isCustomOpenAiEndpoint(rawUrl: String): Boolean {
        val resolved = resolveChatCompletionsEndpoint(rawUrl)
        return sanitizeProxyUrl(rawUrl) != null && resolved != Prefs.DEFAULT_CHATGPT_ENDPOINT
    }

    fun resolveEffectiveApiKey(prefs: Prefs): String {
        return prefs.chatGptApiKey.trim().ifEmpty { prefs.licenseJwtToken.trim() }
    }

    fun hasConfiguredEndpoint(prefs: Prefs): Boolean {
        if (resolveEffectiveApiKey(prefs).isNotBlank()) return true
        if (prefs.chatGptEndpoint.contains("workers.dev", ignoreCase = true)) return true
        if (isCustomOpenAiEndpoint(prefs.chatGptEndpoint)) return true
        val proxy = sanitizeProxyUrl(prefs.aiProxyUrl)
        return proxy != null && !proxy.contains("10.0.2.2")
    }

    fun maskKey(apiKey: String): String {
        val clean = apiKey.trim()
        return when {
            clean.isEmpty() -> "Kosong"
            clean.length <= 10 -> clean.take(3) + "***"
            else -> "${clean.take(7)}...${clean.takeLast(4)}"
        }
    }

    fun saveDynamicConfig(
        prefs: Prefs,
        baseUrlInput: String,
        apiKeyInput: String,
        modelInput: String = ""
    ): ConfigSummary {
        val rawUrl = baseUrlInput.trim()
        val rawKey = apiKeyInput.trim()
        val rawModel = modelInput.trim()

        val resolvedUrl: String
        val resolvedModel: String

        if (rawUrl.isNotEmpty()) {
            resolvedUrl = sanitizeProxyUrl(rawUrl) ?: Prefs.DEFAULT_CHATGPT_ENDPOINT
            resolvedModel = when {
                rawModel.isNotEmpty() -> resolveComboModel(rawModel)
                rawUrl.contains("groq.com", ignoreCase = true) -> "llama-3.3-70b-versatile"
                rawUrl.contains("openrouter.ai", ignoreCase = true) -> "openai/gpt-4o-mini"
                else -> resolveComboModel(prefs.chatGptModel)
            }
        } else {
            when {
                rawKey.startsWith("gsk_") -> {
                    resolvedUrl = "https://api.groq.com/openai/v1/chat/completions"
                    resolvedModel = rawModel.ifEmpty { "llama-3.3-70b-versatile" }
                }
                rawKey.startsWith("sk-or-") -> {
                    resolvedUrl = "https://openrouter.ai/api/v1/chat/completions"
                    resolvedModel = rawModel.ifEmpty { "openai/gpt-4o-mini" }
                }
                else -> {
                    resolvedUrl = if (isCustomOpenAiEndpoint(prefs.chatGptEndpoint)) {
                        prefs.chatGptEndpoint
                    } else {
                        Prefs.DEFAULT_CHATGPT_ENDPOINT
                    }
                    resolvedModel = if (rawModel.isNotEmpty()) {
                        resolveComboModel(rawModel)
                    } else {
                        resolveComboModel(prefs.chatGptModel)
                    }
                }
            }
        }

        prefs.chatGptEndpoint = resolvedUrl
        prefs.chatGptApiKey = rawKey
        prefs.chatGptModel = resolvedModel

        val msg = "Tersimpan! Base URL: $resolvedUrl | Key: ${maskKey(rawKey)} | Model: $resolvedModel"
        return ConfigSummary(resolvedUrl, rawKey, resolvedModel, msg)
    }

    fun saveQuickInput(prefs: Prefs, rawInput: String): ConfigSummary {
        val trimmed = rawInput.trim()
        if (trimmed.contains("|")) {
            val parts = trimmed.split("|").map { it.trim() }
            return saveDynamicConfig(
                prefs,
                parts.getOrNull(0).orEmpty(),
                parts.getOrNull(1).orEmpty(),
                parts.getOrNull(2).orEmpty()
            )
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return saveDynamicConfig(prefs, trimmed, prefs.chatGptApiKey, prefs.chatGptModel)
        }
        return saveDynamicConfig(prefs, "", trimmed, prefs.chatGptModel)
    }

    private fun shouldUseOpenAiCompatible(prefs: Prefs): Boolean {
        return resolveEffectiveApiKey(prefs).isNotBlank() ||
            prefs.chatGptEndpoint.contains("workers.dev", ignoreCase = true) ||
            isCustomOpenAiEndpoint(prefs.chatGptEndpoint)
    }

    private fun customLegacyProxy(prefs: Prefs): String? {
        val base = sanitizeProxyUrl(prefs.aiProxyUrl)
        return if (base != null && !base.contains("10.0.2.2")) base else null
    }

    fun testConnection(prefs: Prefs, onDone: (ConnectionTestResult) -> Unit) {
        val rawEndpoint = prefs.chatGptEndpoint.trim()
        val apiKey = resolveEffectiveApiKey(prefs)
        if (rawEndpoint.isEmpty()) {
            onDone(ConnectionTestResult(ok = false, message = "Base URL belum diisi."))
            return
        }
        val modelsUrl = resolveModelsEndpoint(rawEndpoint)
        val chatUrl = resolveChatCompletionsEndpoint(rawEndpoint)
        executor.execute {
            var conn: HttpURLConnection? = null
            val out = try {
                conn = openHttpConnection(modelsUrl).apply {
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "ClestialBoard/1.0")
                    if (apiKey.isNotEmpty()) {
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                if (code in 200..299) {
                    val models = parseModelIds(body)
                    val summary = if (models.isNotEmpty()) {
                        "Terhubung ke $modelsUrl (HTTP $code). Model (${models.size}): ${models.take(5).joinToString(", ")}"
                    } else {
                        "Terhubung ke $modelsUrl (HTTP $code)."
                    }
                    ConnectionTestResult(ok = true, endpoint = chatUrl, models = models, message = summary)
                } else {
                    ConnectionTestResult(
                        ok = false,
                        endpoint = chatUrl,
                        message = "Gagal HTTP $code dari $modelsUrl${if (body.isNotBlank()) ": ${body.take(140)}" else ""}"
                    )
                }
            } catch (e: Exception) {
                ConnectionTestResult(
                    ok = false,
                    endpoint = chatUrl,
                    message = "Gagal terhubung ke $modelsUrl: ${e.message ?: "Timeout / jaringan tidak terjangkau"}"
                )
            } finally {
                conn?.disconnect()
            }
            mainHandler.post { onDone(out) }
        }
    }

    internal fun parseModelIds(rawJson: String): List<String> {
        val parsed = extractJsonMap(rawJson) ?: return emptyList()
        val list = parsed["data"] as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            (item as? Map<*, *>)?.get("id")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun askQuestion(prefs: Prefs, question: String, onDone: (TextAiResult) -> Unit) {
        askQuestionInternal(prefs, question, onRetryNotice = null, onDone = onDone)
    }

    fun askQuestion(
        prefs: Prefs,
        question: String,
        onRetryNotice: (String) -> Unit,
        onDone: (TextAiResult) -> Unit
    ) {
        askQuestionInternal(prefs, question, onRetryNotice = onRetryNotice, onDone = onDone)
    }

    private fun askQuestionInternal(
        prefs: Prefs,
        question: String,
        onRetryNotice: ((String) -> Unit)?,
        onDone: (TextAiResult) -> Unit
    ) {
        val ep = prefs.chatGptEndpoint.trim()
        if (ep.isEmpty() || ep.contains("celestial-api.lammaganteng.workers.dev", ignoreCase = true)) {
            askGeminiText(question, onDone)
            return
        }
        if (shouldUseOpenAiCompatible(prefs)) {
            askChatGPTInternal(
                apiKey = resolveEffectiveApiKey(prefs),
                endpoint = prefs.chatGptEndpoint,
                model = resolveComboModel(prefs.chatGptModel),
                question = question,
                onRetryNotice = onRetryNotice,
                onDone = onDone
            )
            return
        }
        val base = customLegacyProxy(prefs)
        if (base != null) {
            askQuestion(base, question, onDone)
        } else {
            onDone(TextAiResult(false, error = "Base URL & API Key AI belum diisi. Atur lewat tombol Key atau Setting/Tools."))
        }
    }

    /** Tafsir soal cerita dengan preferensi pengguna (prioritas: ChatGPT akun/key, fallback: 9router). */
    fun parseStoryProblem(prefs: Prefs, storyText: String, onDone: (ParsedMathIntent) -> Unit) {
        if (shouldUseOpenAiCompatible(prefs)) {
            parseStoryProblemChatGPT(resolveEffectiveApiKey(prefs), prefs.chatGptEndpoint, prefs.chatGptModel, storyText, onDone)
            return
        }
        val base = customLegacyProxy(prefs)
        if (base != null) {
            parseStoryProblem(base, storyText, onDone)
        } else {
            onDone(ParsedMathIntent(false, error = "Base URL & API Key AI belum diisi. Atur lewat tombol Key atau Setting/Tools."))
        }
    }

    /** Penjelasan langkah dengan preferensi pengguna (prioritas: ChatGPT akun/key, fallback: 9router). */
    fun explainSolution(
        prefs: Prefs,
        moduleId: String,
        storyText: String,
        solveResult: SolveResult,
        onDone: (TextAiResult) -> Unit
    ) {
        if (shouldUseOpenAiCompatible(prefs)) {
            explainSolutionChatGPT(resolveEffectiveApiKey(prefs), prefs.chatGptEndpoint, prefs.chatGptModel, moduleId, storyText, solveResult, onDone)
            return
        }
        val base = customLegacyProxy(prefs)
        if (base != null) {
            explainSolution(base, moduleId, storyText, solveResult, onDone)
        } else {
            onDone(TextAiResult(false, error = "Base URL & API Key AI belum diisi."))
        }
    }

    /** Tanya langsung ke ChatGPT API (kompatibel OpenAI / browser-extension style). */
    fun askChatGPT(
        apiKey: String,
        endpoint: String = Prefs.DEFAULT_CHATGPT_ENDPOINT,
        model: String = Prefs.DEFAULT_CHATGPT_MODEL,
        question: String,
        onDone: (TextAiResult) -> Unit
    ) {
        askChatGPTInternal(apiKey, endpoint, model, question, onRetryNotice = null, onDone = onDone)
    }

    private fun askChatGPTInternal(
        apiKey: String,
        endpoint: String = Prefs.DEFAULT_CHATGPT_ENDPOINT,
        model: String = Prefs.DEFAULT_CHATGPT_MODEL,
        question: String,
        onRetryNotice: ((String) -> Unit)? = null,
        onDone: (TextAiResult) -> Unit
    ) {
        val clean = question.trim()
        if (clean.isEmpty()) {
            onDone(TextAiResult(false, error = "Ketik pertanyaan terlebih dahulu."))
            return
        }
        val cleanKey = apiKey.trim()
        val ep = resolveChatCompletionsEndpoint(endpoint)
        if (cleanKey.isEmpty() && ep.contains("api.openai.com", ignoreCase = true)) {
            onDone(TextAiResult(false, error = "Base URL / API Key AI belum diisi. Atur melalui tombol Key atau Setting/Tools."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(TextAiResult(false, error = "Batas permintaan tercapai. Tunggu sebentar."))
            return
        }

        executor.execute {
            val reqJson = buildChatPayload(
                model = resolveComboModel(model),
                systemPrompt = "Kamu adalah asisten AI di ClestialKeyboard untuk membantu siswa SMP belajar matematika dan tugas sekolah. Berikan jawaban yang ramah, ringkas, jelas, dan akurat dalam Bahasa Indonesia.",
                userPrompt = clean.take(2000),
                temperature = 0.6
            )

            val res = postChatGpt(ep, cleanKey, reqJson, onRetryNotice)
            mainHandler.post { onDone(res) }
        }
    }

    /** Bentuk payload JSON Vision untuk endpoint /v1/gemini/scan dengan prompt full screen. */
    fun buildGeminiScanPayload(
        base64Jpeg: String,
        prompt: String = FULLSCREEN_VISION_SCAN_PROMPT,
        model: String = Prefs.DEFAULT_CHATGPT_MODEL
    ): String {
        return JSONObject().apply {
            put("image", base64Jpeg)
            put("prompt", prompt)
            put("model", resolveComboModel(model))
        }.toString()
    }

    /** Analisis gambar (Base64 JPEG) langsung via Cloudflare Worker /v1/gemini/scan (Google Gemini). */
    fun askGeminiText(
        question: String,
        onDone: (TextAiResult) -> Unit
    ) {
        val cleanQ = question.trim()
        if (cleanQ.isEmpty()) {
            onDone(TextAiResult(false, error = "Ketik pertanyaan terlebih dahulu."))
            return
        }
        executor.execute {
            val endpoint = "https://celestial-api.lammaganteng.workers.dev/v1/gemini/scan"
            val reqJson = buildGeminiScanPayload("", cleanQ)
            var conn: HttpURLConnection? = null
            val result = try {
                conn = openHttpConnection(endpoint).apply {
                    requestMethod = "POST"
                    readTimeout = 35_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "ClestialBoard/1.0")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(reqJson) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
                val respText = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                if (code !in 200..299 || respText.isBlank()) {
                    val err = try {
                        JSONObject(respText).optString("error", "HTTP $code")
                    } catch (_: Exception) {
                        "HTTP $code"
                    }
                    TextAiResult(false, error = err)
                } else {
                    val text = try {
                        val obj = JSONObject(respText)
                        obj.optString("text", "").trim()
                    } catch (_: Exception) {
                        respText.trim()
                    }
                    if (text.isBlank()) TextAiResult(false, error = "Respons Gemini kosong")
                    else TextAiResult(true, text = text)
                }
            } catch (e: Exception) {
                TextAiResult(false, error = "Koneksi ke Gemini gagal: ${e.message}")
            } finally {
                conn?.disconnect()
            }
            onDone(result)
        }
    }

    fun askGeminiScan(
        base64Jpeg: String,
        prompt: String = FULLSCREEN_VISION_SCAN_PROMPT,
        onDone: (TextAiResult) -> Unit
    ) {
        val cleanB64 = base64Jpeg.trim()
        if (cleanB64.isEmpty()) {
            onDone(TextAiResult(false, error = "Data gambar kosong."))
            return
        }
        executor.execute {
            val endpoint = "https://celestial-api.lammaganteng.workers.dev/v1/gemini/scan"
            val reqJson = buildGeminiScanPayload(cleanB64, prompt)
            var conn: HttpURLConnection? = null
            val result = try {
                conn = openHttpConnection(endpoint).apply {
                    requestMethod = "POST"
                    readTimeout = 35_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "ClestialBoard/1.0")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(reqJson) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
                val respText = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                if (code !in 200..299 || respText.isBlank()) {
                    val err = try {
                        JSONObject(respText).optString("error", "HTTP $code")
                    } catch (_: Exception) {
                        "HTTP $code"
                    }
                    TextAiResult(false, error = err)
                } else {
                    val text = try {
                        val obj = JSONObject(respText)
                        obj.optString("text", "").trim()
                    } catch (_: Exception) {
                        respText.trim()
                    }
                    if (text.isBlank()) TextAiResult(false, error = "Respons Gemini kosong")
                    else TextAiResult(true, text = text)
                }
            } catch (e: Exception) {
                TextAiResult(false, error = "Koneksi Gemini Vision gagal: ${e.message ?: "timeout"}")
            } finally {
                conn?.disconnect()
            }
            mainHandler.post { onDone(result) }
        }
    }

    /** Analisis gambar (Base64 JPEG) via endpoint 9Router / OpenAI-compatible Vision. */
    fun askVision(
        prefs: Prefs,
        base64Jpeg: String,
        prompt: String = FULLSCREEN_VISION_SCAN_PROMPT,
        onDone: (TextAiResult) -> Unit
    ) {
        val cleanB64 = base64Jpeg.trim()
        if (cleanB64.isEmpty()) {
            onDone(TextAiResult(false, error = "Data gambar kosong."))
            return
        }
        val cleanKey = resolveEffectiveApiKey(prefs)
        val ep = resolveChatCompletionsEndpoint(prefs.chatGptEndpoint)
        if (cleanKey.isEmpty() && ep.contains("api.openai.com", ignoreCase = true)) {
            onDone(TextAiResult(false, error = "Base URL / API Key AI belum diisi. Atur melalui tombol Key atau Setting/Tools."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(TextAiResult(false, error = "Batas permintaan tercapai. Tunggu sebentar."))
            return
        }

        executor.execute {
            val reqJson = buildVisionPayload(
                model = prefs.chatGptModel,
                systemPrompt = "Kamu adalah asisten belajar cerdas. Analisis gambar soal/teks yang dikirim pengguna dan berikan jawaban tepat, ringkas, dan jelas dalam Bahasa Indonesia.",
                userPrompt = prompt,
                base64Jpeg = cleanB64,
                temperature = 0.3
            )
            val res = postChatGpt(ep, cleanKey, reqJson)
            mainHandler.post { onDone(res) }
        }
    }

    /** Tafsir soal cerita langsung via ChatGPT / OpenAI-compatible API. */
    fun parseStoryProblemChatGPT(
        apiKey: String,
        endpoint: String = Prefs.DEFAULT_CHATGPT_ENDPOINT,
        model: String = Prefs.DEFAULT_CHATGPT_MODEL,
        storyText: String,
        onDone: (ParsedMathIntent) -> Unit
    ) {
        val clean = storyText.trim()
        if (clean.isEmpty()) {
            onDone(ParsedMathIntent(false, error = "Masukkan soal cerita terlebih dahulu."))
            return
        }
        val cleanKey = apiKey.trim()
        val ep = resolveChatCompletionsEndpoint(endpoint)
        if (cleanKey.isEmpty() && ep == Prefs.DEFAULT_CHATGPT_ENDPOINT) {
            onDone(ParsedMathIntent(false, error = "Base URL / API Key AI belum diisi. Atur melalui tombol Key atau Setting/Tools."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(ParsedMathIntent(false, error = "Batas permintaan tercapai. Tunggu sebentar."))
            return
        }

        executor.execute {
            val systemPrompt = """
Anda adalah parser soal matematika SMP kelas 9. Terjemahkan soal cerita berikut ke JSON valid untuk solver modul.
Format jawaban HARUS persis JSON murni:
{"modul": "<id_modul>", "input": {"<field>": "<value>"}}

Daftar modul:
- spldv (input: a1, b1, c1, a2, b2, c2)
- power_root (input: sub, a, m, n, x)
- quadratic_eq (input: a, b, c)
- quadratic_func (input: a, b, c, x)
- geom_trans (input: trans_type, sub, points, k, deg)
- congruence_sim (input: sub, s1, s2, s3, s4)
- curved_solid (input: solid, r, t, s, pi_mode)
- statistics (input: data)
- probability (input: jenis, n, target)
- linear_line (input: sub, x1, y1, x2, y2, a, b, c, m, k, p, q, fp, fq)
- plsv (input: expr)

Hanya kembalikan JSON tanpa penjelasan tambahan dan tanpa markdown fence.
""".trimIndent()

            val reqJson = buildChatPayload(
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = clean.take(2000),
                temperature = 0.1
            )

            val net = postChatGpt(ep, cleanKey, reqJson)
            val result = if (!net.ok) {
                ParsedMathIntent(false, error = net.error)
            } else {
                val validated = validateAiModuleJson(net.text)
                validated.copy(model = net.model)
            }
            mainHandler.post { onDone(result) }
        }
    }

    /** Penjelasan langkah penyelesaian soal via ChatGPT / OpenAI-compatible API. */
    fun explainSolutionChatGPT(
        apiKey: String,
        endpoint: String = Prefs.DEFAULT_CHATGPT_ENDPOINT,
        model: String = Prefs.DEFAULT_CHATGPT_MODEL,
        moduleId: String,
        storyText: String,
        solveResult: SolveResult,
        onDone: (TextAiResult) -> Unit
    ) {
        val cleanKey = apiKey.trim()
        val ep = resolveChatCompletionsEndpoint(endpoint)
        if (cleanKey.isEmpty() && ep == Prefs.DEFAULT_CHATGPT_ENDPOINT) {
            onDone(TextAiResult(false, error = "Base URL / API Key AI belum diisi."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(TextAiResult(false, error = "Batas permintaan tercapai."))
            return
        }

        executor.execute {
            val prompt = """
Jelaskan langkah penyelesaian matematika berikut dengan gaya ramah dan mudah dipahami siswa SMP:
Modul: $moduleId
Soal: $storyText
Jawaban: ${solveResult.answer}
Langkah:
${solveResult.steps.joinToString("\n") { "- $it" }}
Cek: ${solveResult.check}
""".trimIndent()

            val reqJson = buildChatPayload(
                model = model,
                systemPrompt = "Kamu adalah guru matematika SMP yang ramah, menjelaskan langkah soal secara bertahap dan mudah dipahami.",
                userPrompt = prompt,
                temperature = 0.5
            )

            val res = postChatGpt(ep, cleanKey, reqJson)
            mainHandler.post { onDone(res) }
        }
    }

    private fun buildChatPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): String {
        val resolvedModel = resolveComboModel(model)
        return JSONObject().apply {
            put("model", resolvedModel)
            put("stream", false)
            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", userPrompt)
                })
            }
            put("messages", messages)
            put("temperature", temperature)
            put("max_tokens", 300)
        }.toString()
    }

    private fun buildVisionPayload(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        base64Jpeg: String,
        temperature: Double
    ): String {
        val resolvedModel = resolveComboModel(model)
        return JSONObject().apply {
            put("model", resolvedModel)
            put("stream", false)
            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", userPrompt)
                        })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$base64Jpeg")
                            })
                        })
                    })
                })
            }
            put("messages", messages)
            put("temperature", temperature)
            put("max_tokens", 300)
        }.toString()
    }

    /** Tanya AI umum dari keyboard / layar belajar melalui proxy 9router. */
    fun askQuestion(proxyBaseUrl: String, question: String, onDone: (TextAiResult) -> Unit) {
        val clean = question.trim()
        if (clean.isEmpty()) {
            onDone(TextAiResult(false, error = "Ketik pertanyaan terlebih dahulu."))
            return
        }
        if (!acquireRateSlot()) {
            onDone(TextAiResult(false, error = "Batas permintaan tercapai. Tunggu sebentar."))
            return
        }
        val base = sanitizeProxyUrl(proxyBaseUrl)
        if (base == null) {
            onDone(TextAiResult(false, error = "URL proxy AI tidak valid."))
            return
        }

        executor.execute {
            val reqJson = JSONObject().put("question", clean.take(2000)).toString()
            val net = postWithRetry("$base/api/ask", reqJson)
            val out = if (!net.ok) {
                net
            } else {
                try {
                    val obj = JSONObject(net.text)
                    TextAiResult(
                        ok = obj.optBoolean("ok", false),
                        text = obj.optString("reply", ""),
                        model = obj.optString("model", ""),
                        error = obj.optString("error", "Respons AI kosong.")
                    )
                } catch (e: Exception) {
                    TextAiResult(false, error = "Format respons AI tidak valid.")
                }
            }
            mainHandler.post { onDone(out) }
        }
    }

    private fun extractModel(rawJson: String): String = try {
        JSONObject(rawJson).optString("model", "")
    } catch (e: Exception) {
        ""
    }

    private fun sanitizeProxyUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else null
    }

    private fun postWithRetry(endpoint: String, jsonBody: String): TextAiResult {
        var lastError = "Server AI tidak terjangkau. Kalkulator manual tetap dapat digunakan."
        for (attempt in 0..MAX_RETRIES) {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttpConnection(endpoint).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                if (code in 200..299) {
                    return TextAiResult(ok = true, text = respText)
                }
                val errMsg = try {
                    JSONObject(respText).optString("error", "Server AI mengembalikan error ($code).")
                } catch (e: Exception) {
                    "Server AI mengembalikan error ($code)."
                }
                lastError = errMsg
                if (code != 429 && code < 500) {
                    return TextAiResult(ok = false, error = lastError)
                }
            } catch (e: Exception) {
                lastError = "Proxy AI tidak aktif atau timeout. Kalkulator manual tetap berjalan penuh."
            } finally {
                conn?.disconnect()
            }
        }
        return TextAiResult(ok = false, error = lastError)
    }

    internal fun parseChatCompletionBody(respText: String): TextAiResult {
        val root = try {
            JSONObject(respText)
        } catch (e: Exception) {
            throw IllegalStateException("Gagal parse JSON respons AI: ${e.message} | Raw body: ${respText.take(600)}", e)
        }
        val choices = root.optJSONArray("choices")
            ?: throw IllegalStateException("Field 'choices' tidak ditemukan | Raw body: ${respText.take(600)}")
        if (choices.length() == 0) {
            throw IllegalStateException("Array 'choices' kosong | Raw body: ${respText.take(600)}")
        }
        val firstChoice = choices.optJSONObject(0)
            ?: throw IllegalStateException("choices[0] bukan objek JSON | Raw body: ${respText.take(600)}")
        val message = firstChoice.optJSONObject("message")
            ?: throw IllegalStateException("choices[0].message tidak ditemukan | Raw body: ${respText.take(600)}")
        val rawContent = message.opt("content")
        val content = when (rawContent) {
            is String -> rawContent.trim()
            is JSONArray -> buildString {
                for (i in 0 until rawContent.length()) {
                    val part = rawContent.optJSONObject(i)
                    val text = part?.optString("text")?.takeIf { it.isNotBlank() }
                    if (text != null) {
                        if (isNotEmpty()) append('\n')
                        append(text)
                    }
                }
            }.trim()
            else -> ""
        }
        if (content.isEmpty()) {
            throw IllegalStateException("choices[0].message.content kosong | Raw body: ${respText.take(600)}")
        }
        return TextAiResult(
            ok = true,
            text = content,
            model = root.optString("model", "").trim()
        )
    }

    private fun postChatGpt(
        endpoint: String,
        apiKey: String,
        jsonBody: String,
        onRetryNotice: ((String) -> Unit)? = null
    ): TextAiResult {
        // Tanpa retry / fallback wait 503/403 agar error langsung tampil cepat di panel keyboard
        return executePostChatGptAttempt(endpoint, apiKey, jsonBody).second
    }

    private fun executePostChatGptAttempt(
        endpoint: String,
        apiKey: String,
        jsonBody: String
    ): Pair<Int, TextAiResult> {
        var lastError = "Gagal menghubungi layanan AI ($endpoint)."
        var lastCode = 0
        for (attempt in 0..MAX_RETRIES) {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttpConnection(endpoint).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "ClestialBoard/1.0")
                    if (apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                val code = conn.responseCode
                lastCode = code
                val stream = if (code == HttpURLConnection.HTTP_OK) conn.inputStream else conn.errorStream ?: conn.inputStream
                val respText = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                if (code != HttpURLConnection.HTTP_OK) {
                    val httpEx = IllegalStateException("HTTP $code dari $endpoint | Raw body: ${respText.take(600)}")
                    if (code == 503 || code == 403 || (code != 429 && code < 500)) {
                        return code to TextAiResult(ok = false, error = httpEx.message ?: "HTTP $code")
                    }
                    throw httpEx
                }
                return code to parseChatCompletionBody(respText)
            } catch (e: IllegalStateException) {
                lastError = e.message ?: "Error respons AI."
                if (!lastError.startsWith("HTTP 429") && !lastError.startsWith("HTTP 5")) {
                    return lastCode to TextAiResult(ok = false, error = lastError)
                }
            } catch (e: Exception) {
                lastError = "Koneksi ke $endpoint gagal atau timeout: ${e.message ?: "periksa internet & URL"}."
            } finally {
                conn?.disconnect()
            }
        }
        return lastCode to TextAiResult(ok = false, error = lastError)
    }

    enum class ExamQuestionType { PG, PG_KOMPLEKS, BENAR_SALAH, ISIAN }

    data class ParsedAutoSolveReply(
        val type: ExamQuestionType,
        val keyRaw: String,
        val letters: List<Char>,
        val trueFalseItems: List<Pair<String, Boolean>>,
        val essayText: String
    )

    fun parseAutoSolveReply(rawText: String): ParsedAutoSolveReply {
        val clean = rawText.trim()
        return try {
            val typeMatch = Regex("""(?i)\[TIPE\s*:\s*([A-Z_]+)\]""").find(clean)
            val rawType = typeMatch?.groupValues?.getOrNull(1)?.uppercase().orEmpty()

            val kunciSegment = Regex("""(?i)\[KUNCI\]\s*([^|\n\r]+)""")
                .find(clean)?.groupValues?.getOrNull(1)?.trim()
                ?: clean.substringAfter("[KUNCI]", clean).substringBefore("|").trim()

            val hasTrueFalse = rawType == "BENAR_SALAH" ||
                Regex("""(?i)\b(benar|salah|true|false)\b""").containsMatchIn(kunciSegment)

            val letters = Regex("""\b([A-E])\b""", RegexOption.IGNORE_CASE)
                .findAll(kunciSegment)
                .map { it.groupValues[1].uppercase()[0] }
                .distinct()
                .toList()

            val resolvedType = when {
                rawType == "BENAR_SALAH" || hasTrueFalse -> ExamQuestionType.BENAR_SALAH
                rawType == "PG_KOMPLEKS" || (kunciSegment.contains(",") && letters.size > 1) -> ExamQuestionType.PG_KOMPLEKS
                rawType == "ISIAN" || rawType == "URAIAN" || rawType == "ESAI" -> ExamQuestionType.ISIAN
                letters.size > 1 -> ExamQuestionType.PG_KOMPLEKS
                letters.size == 1 -> ExamQuestionType.PG
                else -> ExamQuestionType.ISIAN
            }

            val tfItems = if (resolvedType == ExamQuestionType.BENAR_SALAH) {
                kunciSegment.split(",").mapNotNull { part ->
                    val p = part.trim()
                    if (p.isEmpty()) return@mapNotNull null
                    val colonIdx = p.indexOf(':')
                    val hint = if (colonIdx > 0) p.substring(0, colonIdx).trim() else ""
                    val valStr = if (colonIdx > 0) p.substring(colonIdx + 1).trim() else p
                    val isBenar = Regex("""(?i)\b(benar|true|b)\b""").containsMatchIn(valStr) &&
                        !Regex("""(?i)\b(salah|false|s)\b""").containsMatchIn(valStr)
                    hint to isBenar
                }
            } else {
                emptyList()
            }

            val afterKunciFull = if (clean.contains("[KUNCI]", ignoreCase = true)) {
                clean.substringAfter("[KUNCI]")
                    .replace(Regex("""(?i)\[TIPE\s*:[^\]]*\]\s*"""), "")
                    .trim()
            } else {
                clean.replace(Regex("""(?i)\[TIPE\s*:[^\]]*\]\s*"""), "").trim()
            }

            val resolvedEssayText = if (resolvedType == ExamQuestionType.ISIAN) {
                // Untuk esai/isian, pertahankan seluruh langkah multi-baris (Diketahui / Ditanya / Dijawab)
                afterKunciFull.ifEmpty { kunciSegment }.ifEmpty { clean }
            } else {
                kunciSegment.ifEmpty { clean }
            }

            ParsedAutoSolveReply(
                type = resolvedType,
                keyRaw = kunciSegment,
                letters = letters,
                trueFalseItems = tfItems,
                essayText = resolvedEssayText
            )
        } catch (_: Exception) {
            ParsedAutoSolveReply(
                type = ExamQuestionType.PG,
                keyRaw = clean,
                letters = emptyList(),
                trueFalseItems = emptyList(),
                essayText = clean
            )
        }
    }

    /**
     * Parser anti-crash untuk balasan Gemini multi-bahasa (ID/EN).
     * Mendukung format [KUNCI] X, "The answer is C", "Jawabannya C", atau huruf kapital A-E berdiri sendiri.
     * Jika parsing gagal, mengembalikan rawText apa adanya agar tidak pernah kosong atau crash.
     */
    fun formatGeminiScanOutput(rawText: String): String {
        val clean = rawText.trim()
        if (clean.isEmpty()) return ""
        return try {
            if (Regex("""(?i)\[TIPE\s*:\s*(?:ISIAN|URAIAN|ESAI|BENAR_SALAH|PG_KOMPLEKS)\]""").containsMatchIn(clean) ||
                clean.contains("[KUNCI]", ignoreCase = true)
            ) {
                return clean
            }
            if (Regex("""(?i)\[KUNCI\]\s*([A-E])\b""").containsMatchIn(clean)) {
                return clean
            }
            val looseRegex = Regex(
                """(?i)(?:kunci|jawabannya|jawaban|answer(?:\s+is)?|opsi|option)\s*[:\-]?\s*\*{0,2}([A-E])\b"""
            )
            val matchedLetter = looseRegex.find(clean)?.groupValues?.getOrNull(1)?.uppercase()
                ?: Regex("""\b([A-E])\b""").find(clean)?.groupValues?.getOrNull(1)?.uppercase()

            if (!matchedLetter.isNullOrBlank()) {
                "[KUNCI] $matchedLetter | $clean"
            } else {
                clean
            }
        } catch (_: Exception) {
            clean
        }
    }
}
