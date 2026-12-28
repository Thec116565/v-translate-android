package com.vtranslate.live.data

import android.util.Base64
import android.util.LruCache
import com.vtranslate.live.domain.LiveConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

class GeminiPoolClient {

    data class AudioTranslationResult(val sourceText: String, val translatedText: String)

    private val cooldownMap = ConcurrentHashMap<String, Long>()
    private val slidingContext = ArrayDeque<Pair<String, String>>()
    private val rawGoogleCache = LruCache<String, String>(1000)

    @Synchronized
    fun clearContext() {
        slidingContext.clear()
        rawGoogleCache.evictAll()
    }

    @Synchronized
    fun snapshotContext(): List<Pair<String, String>> {
        return slidingContext.toList()
    }

    @Synchronized
    fun appendContext(source: String, translated: String) {
        if (slidingContext.size >= 5) {
            slidingContext.removeFirst()
        }
        slidingContext.addLast(source to translated)
    }

    @Synchronized
    private fun formatContext(): String {
        if (slidingContext.isEmpty()) return "Chưa có câu trước."
        return slidingContext.joinToString("\n") { (s, t) -> "- Gốc: $s => Dịch: $t" }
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

    // Đua song song 3 domain Google Translate, lấy cái về trước (150-300ms)
    suspend fun translateGoogleRawFast(cleanedSource: String, cfg: LiveConfig): Result<String> {
        val text = cleanedSource.trim()
        if (text.isEmpty()) return Result.success("")

        val hasCjk = text.any { it.code in 0x4E00..0x9FFF }
        val src = if (hasCjk) "zh-CN" else normalizeSourceLang(cfg.sourceLanguage)
        val dst = normalizeTargetLang(cfg.targetLanguage)
        val cacheKey = "raw|$src|$dst|$text"

        rawGoogleCache.get(cacheKey)?.let { cached ->
            return Result.success(cached)
        }

        val result = coroutineScope {
            val ch = Channel<String>(Channel.CONFLATED)
            val variants = intArrayOf(1, 2, 3)
            val jobs = mutableListOf<kotlinx.coroutines.Job>()
            for (variant in variants) {
                val job = launch(Dispatchers.IO) {
                    val candidate = requestGoogleTranslate(text, src, dst, variant)
                    if (isValidTranslation(text, candidate, dst) && !candidate.isNullOrBlank()) {
                        ch.trySend(candidate)
                    }
                }
                jobs.add(job)
            }
            val first = withTimeoutOrNull(1600L) {
                ch.receive()
            }
            for (j in jobs) {
                j.cancel()
            }
            ch.close()
            first
        }

        return if (!result.isNullOrBlank()) {
            rawGoogleCache.put(cacheKey, result)
            Result.success(result)
        } else {
            Result.failure(RuntimeException("Google Translate không phản hồi kịp."))
        }
    }

    fun refineTranslation(rawTranslation: String, cleanedSource: String): String {
        val ctx = snapshotContext()
        val analysis = NarrowContextEngine.analyze(cleanedSource, ctx)
        val refined = NarrowContextEngine.postProcess(rawTranslation, analysis)
        val out = refined.ifBlank { rawTranslation.trim() }
        if (out.isNotBlank()) {
            appendContext(analysis.cleanedSource, out)
            if (analysis.cleanedSource.length in 2..20) {
                NarrowContextEngine.learnPhrase(analysis.cleanedSource, out)
            }
        }
        return out
    }

    // Dùng cho nơi cần gọi đồng bộ
    fun translateSubtitleText(sourceText: String, cfg: LiveConfig): Result<String> {
        val text = sourceText.trim()
        if (text.isEmpty()) return Result.success("")

        val cleanedSource = NarrowContextEngine.analyze(text, snapshotContext()).cleanedSource
        val analysis = NarrowContextEngine.analyze(cleanedSource, snapshotContext())
        analysis.directLocalHit?.let { local ->
            appendContext(analysis.cleanedSource, local)
            return Result.success(local)
        }

        val hasCjk = cleanedSource.any { it.code in 0x4E00..0x9FFF }
        val src = if (hasCjk) "zh-CN" else normalizeSourceLang(cfg.sourceLanguage)
        val dst = normalizeTargetLang(cfg.targetLanguage)
        val cacheKey = "raw|$src|$dst|$cleanedSource"

        var raw: String? = rawGoogleCache.get(cacheKey)
        if (raw.isNullOrBlank()) {
            val variants = intArrayOf(1, 2, 3)
            for (variant in variants) {
                val c = requestGoogleTranslate(cleanedSource, src, dst, variant)
                if (isValidTranslation(cleanedSource, c, dst) && !c.isNullOrBlank()) {
                    raw = c
                    break
                }
            }
        }

        val rawFinal = raw
        if (rawFinal.isNullOrBlank()) {
            return Result.failure(RuntimeException("Google Translate không phản hồi."))
        }

        rawGoogleCache.put(cacheKey, rawFinal)
        val refined = refineTranslation(rawFinal, cleanedSource)
        return Result.success(refined.ifBlank { rawFinal })
    }
        fun translateAudioWav(wavBytes: ByteArray, cfg: LiveConfig): Result<AudioTranslationResult> {
        val candidates = buildCandidatePairs(cfg)
        if (candidates.isEmpty()) {
            return Result.failure(IllegalStateException("Chưa nhập Google AI Studio API Key."))
        }

        val b64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt =
            "Nghe đoạn âm thanh ngắn này (ngôn ngữ gốc: ${cfg.sourceLanguage}) và dịch trực tiếp sang ${cfg.targetLanguage}.\n" +
            "Ngữ cảnh các câu trước:\n${formatContext()}\n\n" +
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
                if (parsed.translatedText.isNotBlank()) {
                    appendContext(parsed.sourceText.ifBlank { "(Audio)" }, parsed.translatedText)
                }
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
        if (dst == "vi" && t.any { it.code in 0x4E00..0x9FFF } && source.any { it.code in 0x4E00..0x9FFF }) {
            if (t == source.trim()) return false
        }
        return true
    }

    private fun requestGoogleTranslate(text: String, src: String, dst: String, variant: Int): String? {
        val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val urlStr = when (variant) {
            1 -> "https://translate.google.com/translate_a/single?client=gtx&sl=$src&tl=$dst&dt=t&q=$encoded"
            2 -> "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$src&tl=$dst&q=$encoded"
            else -> "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$src&tl=$dst&dt=t&q=$encoded"
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 800
                readTimeout = 1_000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                )
                setRequestProperty("Accept", "application/json,text/plain,*/*")
                setRequestProperty("Referer", "https://translate.google.com/")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }

            if (variant == 2) parseGoogleDict(body) else parseGoogleSingle(body)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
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
        class HttpStatusException(val code: Int, message: String) : Exception(message)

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
