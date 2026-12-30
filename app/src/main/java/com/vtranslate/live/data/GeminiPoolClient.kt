package com.vtranslate.live.data

import android.content.Context
import android.util.Base64
import android.util.LruCache
import com.vtranslate.live.domain.LiveConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GeminiPoolClient(context: Context? = null) {

    data class AudioTranslationResult(val sourceText: String, val translatedText: String)

    private val cooldownMap = ConcurrentHashMap<String, Long>()
    private val googleCache = LruCache<String, String>(1000)
    private val diskCache: TranslationDiskCache? =
        context?.let { TranslationDiskCache(it.applicationContext) }

    private val deepLxFailCount = AtomicInteger(0)
    private val deepLxCooldownUntil = AtomicLong(0L)

    @Synchronized
    fun clearContext() {
        googleCache.evictAll()
    }

    @Synchronized
    fun snapshotContext(): List<Pair<String, String>> = emptyList()

    @Synchronized
    fun appendContext(source: String, translated: String) {
    }

    fun warmUp() {
        try {
            val req = buildGoogleRequest(
                "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=zh-CN&tl=vi&q=ok"
            )
            httpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun peekCache(sourceText: String, cfg: LiveConfig): String? {
        val text = sourceText.trim()
        if (text.isEmpty()) return null
        val hasCjk = text.any { it.code in 0x4E00..0x9FFF }
        val src = if (hasCjk) "zh-CN" else normalizeSourceLang(cfg.sourceLanguage)
        val dst = normalizeTargetLang(cfg.targetLanguage)
        val key = encodeCacheKey(src, dst, text)

        googleCache.get(key)?.let { return it }
        val disk = diskCache?.get(key)
        if (!disk.isNullOrBlank()) {
            googleCache.put(key, disk)
            return disk
        }
        return null
    }

    private fun isDeepLxCoolingDown(): Boolean =
        System.currentTimeMillis() < deepLxCooldownUntil.get()

    private fun markDeepLxSuccess() {
        deepLxFailCount.set(0)
        deepLxCooldownUntil.set(0L)
    }

    private fun markDeepLxFailure() {
        val count = deepLxFailCount.incrementAndGet()
        if (count >= 3) {
            deepLxCooldownUntil.set(System.currentTimeMillis() + 60_000L)
            deepLxFailCount.set(0)
        }
    }

    suspend fun translateFast(sourceText: String, cfg: LiveConfig): Result<String> =
        withContext(Dispatchers.IO) {
            val text = sourceText.trim()
            if (text.isEmpty()) return@withContext Result.success("")

            val hasCjk = text.any { it.code in 0x4E00..0x9FFF }
            val src = if (hasCjk) "zh-CN" else normalizeSourceLang(cfg.sourceLanguage)
            val dst = normalizeTargetLang(cfg.targetLanguage)
            val key = encodeCacheKey(src, dst, text)

            googleCache.get(key)?.let { return@withContext Result.success(it) }
            diskCache?.get(key)?.let {
                googleCache.put(key, it)
                return@withContext Result.success(it)
            }

            // Đua thực sự: Google 2-3 endpoint + DeepLX (nếu không cooldown).
            // Cái nào về chuẩn trước thì lấy luôn, không chờ cái chậm hơn.
            val useDeepLx = !isDeepLxCoolingDown()
            val picked = coroutineScope {
                val ch = Channel<String>(Channel.CONFLATED)
                val calls = mutableListOf<Call>()
                val jobs = mutableListOf<Job>()
                var total = 0
                val completed = AtomicInteger(0)

                fun addGoogle(variant: Int) {
                    val call = httpClient.newCall(
                        buildGoogleRequest(buildGoogleUrl(text, src, dst, variant))
                    )
                    calls.add(call)
                    total++
                    val job = launch(Dispatchers.IO) {
                        try {
                            val resp = call.await()
                            resp.use { r ->
                                if (r.isSuccessful) {
                                    val body = r.body?.string().orEmpty()
                                    val parsed = parseResponse(body, variant)
                                    if (!parsed.isNullOrBlank() && isValidTranslation(text, parsed, dst)) {
                                        ch.trySend(parsed)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        } finally {
                            if (completed.incrementAndGet() == total) {
                                try { ch.close() } catch (_: Exception) {}
                            }
                        }
                    }
                    jobs.add(job)
                }

                fun addDeepLx() {
                    val req = buildDeepLxRequest(text, src, dst)
                    val call = deepLxClient.newCall(req)
                    calls.add(call)
                    total++
                    val job = launch(Dispatchers.IO) {
                        try {
                            val resp = call.await()
                            resp.use { r ->
                                if (r.isSuccessful) {
                                    val body = r.body?.string().orEmpty().trim()
                                    val parsed = parseDeepLxBody(body)
                                    if (!parsed.isNullOrBlank() && isValidTranslation(text, parsed, dst)) {
                                        markDeepLxSuccess()
                                        ch.trySend(parsed)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        } finally {
                            if (completed.incrementAndGet() == total) {
                                try { ch.close() } catch (_: Exception) {}
                            }
                        }
                    }
                    jobs.add(job)
                }

                // Ưu tiên endpoint nhẹ và nhanh nhất của Google
                addGoogle(3) // clients5
                addGoogle(1) // translate.googleapis
                if (useDeepLx) {
                    addDeepLx()
                }

                val first = withTimeoutOrNull(RACE_TIMEOUT_MS) {
                    try { ch.receive() } catch (_: Exception) { null }
                }

                for (c in calls) c.cancel()
                for (j in jobs) j.cancel()
                try { ch.close() } catch (_: Exception) {}

                if (first.isNullOrBlank() && useDeepLx) {
                    markDeepLxFailure()
                }
                first
            }

            val finalRes = if (!picked.isNullOrBlank()) {
                picked
            } else {
                // Fallback duy nhất 1 lần với timeout ngắn để không treo UI
                requestGoogleTranslateSync(text, src, dst, 3, timeoutMs = 1200)
                    ?: requestGoogleTranslateSync(text, src, dst, 1, timeoutMs = 1200)
            }

            if (!finalRes.isNullOrBlank() && isValidTranslation(text, finalRes, dst)) {
                googleCache.put(key, finalRes)
                diskCache?.put(key, finalRes)
                Result.success(finalRes)
            } else {
                Result.failure(RuntimeException("Không phản hồi."))
            }
        }
        private fun buildDeepLxRequest(text: String, src: String, dst: String): Request {
    val payload = JSONObject().apply {
        put("text", text)
        put("source_lang", toDeepLSource(src, text))
        put("target_lang", toDeepLTarget(dst))
    }.toString()
    return Request.Builder()
        .url(DEEPLX_ENDPOINT)
        .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; Mobile)")
        .header("Accept", "application/json")
        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
}

private fun parseDeepLxBody(body: String): String? {
    if (body.isBlank()) return null
    return try {
        if (body.startsWith("{")) {
            val obj = JSONObject(body)
            val code = obj.optInt("code", 200)
            if (code !in 200..299) return null
            obj.optString("data").ifBlank {
                obj.optString("translatedText").ifBlank {
                    obj.optString("result")
                }
            }.ifBlank { null }
        } else {
            body.trim().ifBlank { null }
        }
    } catch (_: Exception) {
        null
    }
}

private fun toDeepLSource(src: String, text: String): String {
    if (src.equals("zh-CN", true) || src.equals("zh", true)) return "ZH"
    if (src.equals("zh-TW", true)) return "ZH-HANT"
    if (src.equals("ja", true)) return "JA"
    if (src.equals("ko", true)) return "KO"
    if (src.equals("en", true)) return "EN"
    if (src.equals("auto", true)) {
        return when {
            text.any { it.code in 0x3040..0x30FF } -> "JA"
            text.any { it.code in 0xAC00..0xD7AF } -> "KO"
            text.any { it.code in 0x4E00..0x9FFF } -> "ZH"
            else -> "AUTO"
        }
    }
    return "AUTO"
}

private fun toDeepLTarget(dst: String): String {
    return when (dst.lowercase()) {
        "vi", "vi-vn" -> "VI"
        "zh", "zh-cn" -> "ZH"
        "zh-tw" -> "ZH-HANT"
        "ja" -> "JA"
        "ko" -> "KO"
        "en", "en-us" -> "EN-US"
        "en-gb" -> "EN-GB"
        else -> "VI"
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    val call = this
    cont.invokeOnCancellation { call.cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWith(Result.failure<Response>(e))
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resumeWith(Result.success(response))
            else response.close()
        }
    })
}

fun translateSubtitleText(sourceText: String, cfg: LiveConfig): Result<String> {
    val text = sourceText.trim()
    if (text.isEmpty()) return Result.success("")

    val hasCjk = text.any { it.code in 0x4E00..0x9FFF }
    val src = if (hasCjk) "zh-CN" else normalizeSourceLang(cfg.sourceLanguage)
    val dst = normalizeTargetLang(cfg.targetLanguage)
    val key = encodeCacheKey(src, dst, text)

    googleCache.get(key)?.let { return Result.success(it) }
    diskCache?.get(key)?.let {
        googleCache.put(key, it)
        return Result.success(it)
    }

    for (variant in intArrayOf(3, 1, 2)) {
        val c = requestGoogleTranslateSync(text, src, dst, variant, timeoutMs = 1500)
        if (!c.isNullOrBlank() && isValidTranslation(text, c, dst)) {
            googleCache.put(key, c)
            diskCache?.put(key, c)
            return Result.success(c)
        }
    }
    return Result.failure(RuntimeException("Google Translate không phản hồi."))
}

private fun encodeCacheKey(src: String, dst: String, text: String): String {
    val raw = "$src|$dst|$text"
    return Base64.encodeToString(
        raw.toByteArray(Charsets.UTF_8),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
}

private fun buildGoogleUrl(text: String, src: String, dst: String, variant: Int): String {
    val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    return when (variant) {
        1 -> "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$src&tl=$dst&dt=t&q=$encoded"
        2 -> "https://translate.google.com/translate_a/single?client=gtx&sl=$src&tl=$dst&dt=t&q=$encoded"
        else -> "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$src&tl=$dst&q=$encoded"
    }
}

private fun buildGoogleRequest(url: String): Request {
    return Request.Builder()
        .url(url)
        .header(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )
        .header("Accept", "application/json,text/plain,*/*")
        .header("Referer", "https://translate.google.com/")
        .get()
        .build()
}

private fun parseResponse(body: String, variant: Int): String? {
    return if (variant == 3) parseGoogleDict(body) else parseGoogleSingle(body)
}

private fun requestGoogleTranslateSync(
    text: String,
    src: String,
    dst: String,
    variant: Int,
    timeoutMs: Int = 1200
): String? {
    val url = buildGoogleUrl(text, src, dst, variant)
    val req = buildGoogleRequest(url)
    return try {
        val client = httpClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            val parsed = parseResponse(body, variant)
            if (!parsed.isNullOrBlank() && isValidTranslation(text, parsed, dst)) parsed else null
        }
    } catch (_: Exception) {
        null
    }
}
    fun translateAudioWav(wavBytes: ByteArray, cfg: LiveConfig): Result<AudioTranslationResult> {
        val candidates = buildCandidatePairs(cfg)
        if (candidates.isEmpty()) {
            return Result.failure(IllegalStateException("Chưa nhập Google AI Studio API Key."))
        }

        val b64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt =
            "Nghe đoạn âm thanh ngắn này (ngôn ngữ gốc: ${cfg.sourceLanguage}) và dịch trực tiếp sang ${cfg.targetLanguage}.\n" +
            "Trả về ĐÚNG JSON 1 dòng: {\"source\": \"câu gốc\", \"translation\": \"bản dịch ngắn gọn tự nhiên\"}\n" +
            "Nếu chỉ có nhạc nền/tiếng ồn không có tiếng người nói, trả về: {\"source\": \"\", \"translation\": \"\"}"

        val parts = JSONArray()
            .put(JSONObject().apply {
                put("inlineData", JSONObject().apply {
                    put("mimeType", "audio/wav")
                    put("data", b64Audio)
                })
            })
            .put(JSONObject().put("text", prompt))

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", JSONObject().put("temperature", 0.15))
        }

        var lastError: Throwable? = null
        for ((apiKey, model) in candidates) {
            try {
                val raw = executeGenerateContent(apiKey, model, payload)
                val parsed = parseAudioJson(raw)
                return Result.success(parsed)
            } catch (e: HttpStatusException) {
                lastError = e
                if (e.code == 429 || e.message?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true) {
                    cooldownMap["$apiKey|$model"] = System.currentTimeMillis() + 60_000L
                    continue
                }
                if (e.code == 404) {
                    cooldownMap["$apiKey|$model"] = System.currentTimeMillis() + 86_400_000L
                    continue
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        return Result.failure(lastError ?: RuntimeException("Lỗi dịch âm thanh."))
    }

    private fun buildCandidatePairs(cfg: LiveConfig): List<Pair<String, String>> {
        val keys = cfg.apiKeys.map { it.trim() }.filter { it.isNotEmpty() }
        if (keys.isEmpty()) return emptyList()

        val models = mutableListOf(cfg.preferredModel)
        if (cfg.autoRotateFlashModels) {
            for (m in cfg.flashModelPool) {
                if (m !in models) models.add(m)
            }
        }

        val now = System.currentTimeMillis()
        val active = mutableListOf<Pair<String, String>>()
        val cooling = mutableListOf<Pair<String, String>>()

        for (model in models) {
            for (key in keys) {
                val readyAt = cooldownMap["$key|$model"] ?: 0L
                if (now >= readyAt) active.add(key to model) else cooling.add(key to model)
            }
        }
        return active + cooling
    }

    fun fetchAvailableModels(apiKey: String): Result<List<String>> {
        return runCatching {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models?key=${apiKey.trim()}"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                if (code !in 200..299) {
                    throw HttpStatusException(code, "HTTP $code: ${respText.take(200)}")
                }
                val root = JSONObject(respText)
                val arr = root.optJSONArray("models") ?: JSONArray()
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val name = m.optString("name", "").removePrefix("models/")
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                    if (name.contains("gemini", ignoreCase = true) && methods.contains("generateContent")) {
                        out.add(name)
                    }
                }
                out.distinct().sorted()
            } finally {
                conn.disconnect()
            }
        }
    }

    fun testConnection(apiKey: String, model: String): Result<String> {
        return runCatching {
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK only.")))
                }))
            }
            val resp = executeGenerateContent(apiKey.trim(), model.trim(), body)
            "Kết nối thành công ($model): ${resp.take(40)}"
        }
    }

    private fun normalizeSourceLang(lang: String): String {
        val l = lang.trim().lowercase()
        return when {
            l.isEmpty() || l.contains("auto") || l.contains("tự động") || l.contains("tu dong") -> "auto"
            l.contains("zh-tw") || l.contains("zh-hk") || l.contains("zh-hant") ||
                l.contains("phồn") || l.contains("traditional") -> "zh-TW"
            l.contains("zh") || l.contains("chinese") || l.contains("trung") ||
                l.contains("中文") -> "zh-CN"
            l.contains("japanese") || l.contains("nhật") || l == "ja" -> "ja"
            l.contains("korean") || l.contains("hàn") || l == "ko" -> "ko"
            l.contains("english") || l.contains("tiếng anh") || l == "en" -> "en"
            else -> "auto"
        }
    }

    private fun normalizeTargetLang(lang: String): String {
        val l = lang.trim().lowercase()
        return when {
            l.contains("việt") || l.contains("viet") || l == "vi" || l.contains("vn") -> "vi"
            l.contains("zh-tw") || l.contains("phồn") -> "zh-TW"
            l.contains("zh") || l.contains("chinese") || l.contains("trung") -> "zh-CN"
            l.contains("japanese") || l.contains("nhật") || l == "ja" -> "ja"
            l.contains("korean") || l.contains("hàn") || l == "ko" -> "ko"
            l.contains("english") || l.contains("tiếng anh") || l == "en" -> "en"
            else -> "vi"
        }
    }

    private fun isValidTranslation(source: String, translated: String?, dst: String): Boolean {
        if (translated.isNullOrBlank()) return false
        val t = translated.trim()
        if (t == source.trim()) return false
        if (t.length > 300) return false
        if (dst == "vi") {
            val cjk = t.count { it.code in 0x4E00..0x9FFF }
            if (cjk > 0 && cjk.toFloat() / t.length > 0.4f) return false
        }
        return true
    }

    private fun parseGoogleSingle(body: String): String? {
        return try {
            val root = JSONArray(body)
            val segments = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                val txt = seg.optString(0, "")
                if (txt.isNotEmpty()) sb.append(txt)
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseGoogleDict(body: String): String? {
        return try {
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                val sentences = obj.optJSONArray("sentences") ?: return null
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val s = sentences.optJSONObject(i) ?: continue
                    sb.append(s.optString("trans", ""))
                }
                return sb.toString().trim().ifEmpty { null }
            }

            val root = JSONArray(trimmed)
            val sb = StringBuilder()
            for (i in 0 until root.length()) {
                when (val item = root.opt(i)) {
                    is String -> sb.append(item)
                    is JSONArray -> {
                        val first = item.opt(0)
                        sb.append(if (first is String) first else extractFirstString(first))
                    }
                }
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractFirstString(node: Any?): String {
        return when (node) {
            is String -> node
            is JSONArray -> if (node.length() == 0) "" else extractFirstString(node.opt(0))
            is JSONObject -> node.optString("trans", "").ifEmpty { node.optString("translation", "") }
            else -> ""
        }
    }

    private fun executeGenerateContent(apiKey: String, model: String, body: JSONObject): String {
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }

        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                throw HttpStatusException(code, "HTTP $code: ${respText.take(240)}")
            }
            return extractCandidateText(respText)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val DEEPLX_ENDPOINT = "https://dplx.xi-xu.me/deepl"
        private const val RACE_TIMEOUT_MS = 950L

        class HttpStatusException(val code: Int, message: String) : Exception(message)

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(800, TimeUnit.MILLISECONDS)
                .readTimeout(1200, TimeUnit.MILLISECONDS)
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .retryOnConnectionFailure(true)
                .build()
        }

        private val deepLxClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(800, TimeUnit.MILLISECONDS)
                .readTimeout(1200, TimeUnit.MILLISECONDS)
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .retryOnConnectionFailure(true)
                .build()
        }

        fun extractCandidateText(rawJsonResponse: String): String {
            val root = JSONObject(rawJsonResponse)
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val t = parts.optJSONObject(i)?.optString("text", "") ?: ""
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString().trim()
        }

        fun parseAudioJson(rawText: String): AudioTranslationResult {
            var cleaned = rawText.trim()
            if (cleaned.startsWith("```")) {
                cleaned = cleaned.replace(Regex("^```[a-zA-Z]*\\s*"), "").replace(Regex("\\s*```$"), "")
            }
            val startIdx = cleaned.indexOf('{')
            val endIdx = cleaned.lastIndexOf('}')
            if (startIdx >= 0 && endIdx > startIdx) {
                cleaned = cleaned.substring(startIdx, endIdx + 1)
            }
            return try {
                val obj = JSONObject(cleaned)
                AudioTranslationResult(
                    sourceText = obj.optString("source", "").trim(),
                    translatedText = obj.optString("translation", "").trim(),
                )
            } catch (_: Exception) {
                AudioTranslationResult("", "")
            }
        }
    }
}

private class TranslationDiskCache(context: Context) {
    private val prefs = context.getSharedPreferences("vt_translation_cache", Context.MODE_PRIVATE)
    private val mem = ConcurrentHashMap<String, String>()

    init {
        try {
            for ((k, v) in prefs.all) {
                if (k is String && v is String) mem[k] = v
            }
        } catch (_: Exception) {
        }
    }

    fun get(key: String): String? = mem[key]

    fun put(key: String, value: String) {
        if (key.isEmpty() || value.isEmpty()) return
        mem[key] = value
        if (mem.size > 1500) {
            val editor = prefs.edit()
            val keysToRemove = mem.keys.take(200)
            for (k in keysToRemove) {
                mem.remove(k)
                editor.remove(k)
            }
            editor.apply()
        }
        prefs.edit().putString(key, value).apply()
    }
}
