package com.vtranslate.live.data

import android.util.Base64
import android.util.LruCache
import com.vtranslate.live.domain.LiveConfig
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

/**
 * Google AI Studio Gemini Pool REST Client for Android with:
 * - Automatic multi-key and Flash model rotation on HTTP 429 quota limits
 * - 5-line Sliding Context Window for accurate pronouns & natural Vietnamese dubbing
 * - 1-Hop Inline Audio (WAV -> Translated JSON) and Text Translation
 *
 * Updated: translateSubtitleText now uses free Google Translate endpoint
 * (no API key, no Gemini quota 429 for OCR subtitle mode).
 */
class GeminiPoolClient {

    data class AudioTranslationResult(val sourceText: String, val translatedText: String)

    private val cooldownMap = ConcurrentHashMap<String, Long>() // "key|model" -> readyAtEpochMs
    private val slidingContext = ArrayDeque<Pair<String, String>>()
    private val translationCache = LruCache<String, String>(300)
    private var lastGoogleRequestAt = 0L

    @Synchronized
    fun clearContext() {
        slidingContext.clear()
    }

    @Synchronized
    private fun appendContext(source: String, translated: String) {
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
                if (now >= readyAt) {
                    active.add(key to model)
                } else {
                    cooling.add(key to model)
                }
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

    @Synchronized
    fun translateSubtitleText(sourceText: String, cfg: LiveConfig): Result<String> {
        val text = sourceText.trim()
        if (text.isEmpty()) return Result.success("")

        val src = normalizeSourceLang(cfg.sourceLanguage)
        val dst = normalizeTargetLang(cfg.targetLanguage)
        val cacheKey = "$src|$dst|$text"

        translationCache.get(cacheKey)?.let { cached ->
            return Result.success(cached)
        }

        throttleGoogle()

        var translated = requestGoogleTranslate(text, src, dst, variant = 1)
        if (translated.isNullOrBlank()) {
            sleepQuietly(450L)
            translated = requestGoogleTranslate(text, src, dst, variant = 2)
        }
        if (translated.isNullOrBlank()) {
            sleepQuietly(700L)
            translated = requestGoogleTranslate(text, src, dst, variant = 1)
        }

        return if (!translated.isNullOrBlank()) {
            appendContext(text, translated)
            translationCache.put(cacheKey, translated)
            Result.success(translated)
        } else {
            Result.failure(RuntimeException("Google Translate tạm thời không phản hồi. Kiểm tra mạng rồi thử lại."))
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
        return when (lang.trim().lowercase()) {
            "", "auto" -> "auto"
            "zh", "zh-cn", "zh-hans", "zh_cn", "chinese", "trung", "tiếng trung", "tieng trung" -> "zh-CN"
            "zh-tw", "zh-hk", "zh-hant" -> "zh-TW"
            "en", "english" -> "en"
            "ko", "korean" -> "ko"
            "ja", "japanese" -> "ja"
            else -> lang.trim()
        }
    }

    private fun normalizeTargetLang(lang: String): String {
        return when (lang.trim().lowercase()) {
            "", "vi", "vi-vn", "vi_vn", "vietnamese", "tiếng việt", "tieng viet" -> "vi"
            "en", "english" -> "en"
            "zh", "zh-cn" -> "zh-CN"
            else -> lang.trim()
        }
    }

    private fun throttleGoogle(minIntervalMs: Long = 300L) {
        val now = System.currentTimeMillis()
        val wait = minIntervalMs - (now - lastGoogleRequestAt)
        if (wait > 0) sleepQuietly(wait)
        lastGoogleRequestAt = System.currentTimeMillis()
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun requestGoogleTranslate(
        text: String,
        src: String,
        dst: String,
        variant: Int
    ): String? {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val urlStr = when (variant) {
            2 -> "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$src&tl=$dst&q=$encoded"
            else -> "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$src&tl=$dst&dt=t&q=$encoded"
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            if (variant == 2) parseGoogleVariant2(body) else parseGoogleVariant1(body)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseGoogleVariant1(body: String): String? {
        return try {
            val root = JSONArray(body)
            val segments = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                if (!seg.isNull(0)) {
                    sb.append(seg.optString(0, ""))
                }
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseGoogleVariant2(body: String): String? {
        return try {
            val root = JSONArray(body)
            val sb = StringBuilder()
            for (i in 0 until root.length()) {
                when (val item = root.get(i)) {
                    is JSONArray -> {
                        if (item.length() > 0 && !item.isNull(0)) {
                            val first = item.get(0)
                            if (first is JSONArray && first.length() > 0 && !first.isNull(0)) {
                                sb.append(first.optString(0, ""))
                            } else if (first is String) {
                                sb.append(first)
                            }
                        }
                    }
                    is String -> sb.append(item)
                }
            }
            sb.toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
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
