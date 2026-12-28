package com.vtranslate.live.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Narrow contextual AI engine (chạy 100% trong RAM, không gọi mạng):
 * - Sửa lỗi OCR chữ Hán
 * - Phân loại bối cảnh phim ngắn từ 5 câu ngữ cảnh
 * - Chọn đại từ xưng hô tiếng Việt (anh/em/cô/mày/tao...)
 * - Bộ nhớ cụm từ phim ngắn + tự học cụm lặp lại
 * - Hậu kỳ câu dịch Google Translate cho tự nhiên kiểu Vietsub
 */
object NarrowContextEngine {

    data class Analysis(
        val cleanedSource: String,
        val scene: Scene,
        val addresseePronoun: String,
        val speakerPronoun: String,
        val characterNames: List<String>,
        val directLocalHit: String?,
        val contextHint: String
    )

    enum class Scene {
        ROMANCE,      // ngôn tình hiện đại
        CEO_CONFLICT, // tổng tài / công ty / đối đầu
        FAMILY,       // gia đình
        REVENGE,      // trả thù / xung đột gay gắt
        PERIOD,       // cổ trang
        GENERAL
    }

    private const val MAX_PHRASES = 1500
    private val phraseMemory = ConcurrentHashMap<String, String>()
    private val phraseOrder = ConcurrentLinkedQueue<String>()

    // Regex biên dịch sẵn để hậu kỳ dưới 1ms/câu
    private val banRegex = Regex("(?<!\\p{L})bạn(?!\\p{L})", RegexOption.IGNORE_CASE)
    private val cuaBanRegex = Regex("(?<!\\p{L})của bạn(?!\\p{L})", RegexOption.IGNORE_CASE)
    private val cacBanRegex = Regex("(?<!\\p{L})các bạn(?!\\p{L})", RegexOption.IGNORE_CASE)
    private val startsToiRegex = Regex("^Tôi\\s+", RegexOption.IGNORE_CASE)
    private val cuaToiRegex = Regex("(?<!\\p{L})của tôi(?!\\p{L})", RegexOption.IGNORE_CASE)
    private val multiSpaceRegex = Regex("\\s+")
    private val cjkBetweenSpacesRegex = Regex("(?<=[\\u4e00-\\u9fff])\\s+(?=[\\u4e00-\\u9fff])")
    private val punctuationNoSpaceBefore = Regex("\\s+([,.!?;:])")
    private val commaSpaceRegex = Regex("\\s*,\\s*")

    // Cụm từ phim ngắn phổ biến
    private val defaultPhrases = mapOf(
        "可今晚" to "Nhưng tối nay...",
        "可今" to "Nhưng hôm nay...",
        "你敢吗" to "Anh dám không?",
        "你敢" to "Anh dám à?",
        "不可能" to "Không thể nào",
        "放开我" to "Buông tôi ra",
        "放开她" to "Buông cô ấy ra",
        "放开他" to "Buông anh ấy ra",
        "滚出去" to "Cút ra ngoài",
        "你想死吗" to "Anh muốn chết à?",
        "你在开玩笑吗" to "Anh đang đùa à?",
        "别碰我" to "Đừng chạm vào tôi",
        "我不会原谅你" to "Tôi sẽ không tha thứ cho anh",
        "对不起" to "Xin lỗi",
        "谢谢你" to "Cảm ơn anh",
        "我爱你" to "Em yêu anh",
        "我们离婚吧" to "Mình ly hôn đi",
        "签字" to "Ký đi",
        "你疯了吗" to "Anh điên rồi à?",
        "你怎么敢" to "Sao anh dám",
        "江寻" to "Giang Tầm",
        "喜不喜欢" to "có thích hay không"
    )

    private val ocrFixes = listOf(
        "己经" to "已经",
        "末来" to "未来",
        "他门" to "他们",
        "找们" to "我们",
        "甚致" to "甚至",
        "因该" to "应该",
        "在见" to "再见",
        "以经" to "已经",
        "什么" to "什么",
        "呌" to "叫",
        "旳" to "的",
        "冭" to "太",
        "厛" to "听"
    )

    private val sceneKeywords = mapOf(
        Scene.CEO_CONFLICT to listOf(
            "总裁", "合同", "公司", "秘书", "项目", "签字", "离婚协议", "董事会", "收购", "破产", "江总", "董事长"
        ),
        Scene.ROMANCE to listOf(
            "喜欢", "爱", "老婆", "老公", "吻", "抱", "结婚", "未婚妻", "未婚夫", "吃醋", "女朋友", "男朋友", "心动"
        ),
        Scene.FAMILY to listOf(
            "爸爸", "妈妈", "爸", "妈", "女儿", "儿子", "爷爷", "奶奶", "家里", "孩子", "父母"
        ),
        Scene.REVENGE to listOf(
            "死", "杀", "报复", "背叛", "跪下", "付出代价", "放过", "报仇", "废了你", "滚"
        ),
        Scene.PERIOD to listOf(
            "王爷", "皇后", "陛下", "臣妾", "皇上", "太子", "公主", "本宫", "妾身", "奴才", "臣"
        )
    )

    private val nameTitleRegex = Regex("([\\u4e00-\\u9fff]{1,3}(?:总|少|爷|姐|哥|叔|姨|先生|小姐|夫人|总裁))")

    init {
        defaultPhrases.forEach { (k, v) -> putPhraseInternal(k, v) }
    }

    fun analyze(sourceText: String, context: List<Pair<String, String>>): Analysis {
        val cleaned = fixOcr(sourceText)
        val joinedContext = context.joinToString(" ") { it.first }
        val fullForScene = "$joinedContext $cleaned"

        val scene = classifyScene(fullForScene)
        val names = extractNames(context.map { it.first } + cleaned)
        val (addressee, speaker) = choosePronouns(scene, joinedContext, cleaned)

        val exact = findExactPhrase(cleaned)
            ?: if (cleaned.length <= 14) findPhraseInside(joinedContext + cleaned) else null

        val hint = buildContextHint(scene, addressee, speaker, names)
        return Analysis(
            cleanedSource = cleaned,
            scene = scene,
            addresseePronoun = addressee,
            speakerPronoun = speaker,
            characterNames = names,
            directLocalHit = exact,
            contextHint = hint
        )
    }

    fun postProcess(rawTranslation: String, analysis: Analysis): String {
        var text = rawTranslation.trim()
        if (text.isEmpty()) return ""

        text = cleanPunctuation(text)
        text = stripLlmPrefixes(text)

        // 1) Sửa "các bạn" -> "mọi người"
        text = cacBanRegex.replace(text, "mọi người")
        // 2) Sửa "của bạn" -> "của <addressee>"
        text = cuaBanRegex.replace(text, "của ${analysis.addresseePronoun}")

        // 3) Sửa "bạn" đứng riêng -> addressee, trừ cụm từ ghép như bạn gái/trai/bè/học
        text = replaceStandaloneBan(text, analysis.addresseePronoun)

        // 4) Câu thân mật/tổng tài: đổi "tôi" cứng đầu câu nếu cần
        if (analysis.speakerPronoun != "tôi" &&
            (analysis.scene == Scene.ROMANCE || analysis.scene == Scene.CEO_CONFLICT)
        ) {
            text = startsToiRegex.replace(text) { m ->
                val word = analysis.speakerPronoun
                word.replaceFirstChar { it.uppercase() } + " "
            }
            text = cuaToiRegex.replace(text, "của ${analysis.speakerPronoun}")
        }

        // 5) Nếu còn sót chữ Hán (Google lỗi) thì thử tra bộ nhớ
        if (text.any { it.code in 0x4E00..0x9FFF }) {
            findExactPhrase(analysis.cleanedSource)?.let { return it }
        }

        // 6) Giữ tên nhân vật nếu Google phiên âm sai thành "anh ấy/cô ấy" khi câu ngắn
        if (analysis.characterNames.size == 1 && text.length <= 24) {
            val n = analysis.characterNames[0]
            if (analysis.cleanedSource.contains(n) && !text.contains(n)) {
                // Không ép thay đổi ngữ pháp; chỉ thay nếu raw có "anh ấy" hoặc "cô ấy"
                text = text.replace("anh ấy", n).replace("cô ấy", n)
            }
        }

        return text.trim()
    }

    fun learnPhrase(source: String, translated: String) {
        val s = source.trim()
        val t = translated.trim()
        if (s.length in 2..24 && t.isNotBlank() && !s.any { it.isDigit() }) {
            putPhraseInternal(s, t)
        }
    }

    private fun putPhraseInternal(source: String, translated: String) {
        if (phraseMemory.size >= MAX_PHRASES) {
            val oldest = phraseOrder.poll()
            if (oldest != null) phraseMemory.remove(oldest)
        }
        if (!phraseMemory.containsKey(source)) {
            phraseOrder.offer(source)
        }
        phraseMemory[source] = translated
    }

    private fun fixOcr(text: String): String {
        var out = text.trim()
        for ((wrong, right) in ocrFixes) {
            out = out.replace(wrong, right)
        }
        out = cjkBetweenSpacesRegex.replace(out, "")
        out = out.trim(' ', '\n', '\t', '。', '.', ',', '，')
        return out.trim()
    }

    private fun classifyScene(text: String): Scene {
        var best = Scene.GENERAL
        var bestScore = 0
        for ((scene, keywords) in sceneKeywords) {
            var score = 0
            for (kw in keywords) {
                if (text.contains(kw)) score++
            }
            if (score > bestScore) {
                bestScore = score
                best = scene
            }
        }
        return best
    }

    private fun extractNames(texts: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (t in texts) {
            nameTitleRegex.findAll(t).forEach { m ->
                val name = m.groupValues.getOrNull(1)?.trim().orEmpty()
                if (name.isNotEmpty()) out.add(name)
            }
        }
        return out.take(4).toList()
    }

    private fun choosePronouns(
        scene: Scene,
        context: String,
        current: String
    ): Pair<String, String> {
        val all = "$context $current"
        return when (scene) {
            Scene.ROMANCE -> {
                when {
                    all.contains("姐姐") || all.contains("姐") -> "chị" to "em"
                    all.contains("哥哥") || all.contains("哥") -> "anh" to "em"
                    all.contains("老婆") || all.contains("老婆") -> "em" to "anh"
                    else -> "em" to "anh"
                }
            }
            Scene.CEO_CONFLICT -> {
                when {
                    all.contains("老婆") -> "em" to "anh"
                    all.contains("老公") -> "anh" to "em"
                    all.contains("总裁") || all.contains("先生") -> "cô" to "anh"
                    else -> "cô" to "tôi"
                }
            }
            Scene.FAMILY -> {
                when {
                    all.contains("妈") || all.contains("母亲") -> "con" to "mẹ"
                    all.contains("爸") || all.contains("父亲") -> "con" to "bố"
                    all.contains("爷爷") || all.contains("奶奶") -> "cháu" to "ông"
                    else -> "con" to "bố"
                }
            }
            Scene.REVENGE -> "mày" to "tao"
            Scene.PERIOD -> {
                when {
                    all.contains("陛下") || all.contains("皇上") -> "bệ hạ" to "thần"
                    all.contains("王爷") -> "vương gia" to "thiếp"
                    all.contains("太子") -> "điện hạ" to "ta"
                    else -> "người" to "ta"
                }
            }
            Scene.GENERAL -> "anh" to "tôi"
        }
    }

    private fun buildContextHint(
        scene: Scene,
        addressee: String,
        speaker: String,
        names: List<String>
    ): String {
        val base = "Bối cảnh: $scene. Gọi đối phương '$addressee', tự xưng '$speaker'."
        return if (names.isNotEmpty()) "$base Tên: ${names.joinToString(", ")}." else base
    }

    private fun findExactPhrase(text: String): String? {
        return phraseMemory[text.trim()]
    }

    private fun findPhraseInside(text: String): String? {
        for ((k, v) in phraseMemory) {
            if (k.length >= 3 && text.contains(k)) {
                return v
            }
        }
        return null
    }

    private fun cleanPunctuation(text: String): String {
        var out = text
            .replace("。。。", "...")
            .replace("……", "...")
            .replace("，", ",")
            .replace("。", ".")
            .replace("！", "!")
            .replace("？", "?")
            .replace("；", ";")
            .replace("：", ":")
        out = commaSpaceRegex.replace(out, ", ")
        out = punctuationNoSpaceBefore.replace(out, "$1")
        out = multiSpaceRegex.replace(out, " ")
        return out.trim()
    }

    private fun stripLlmPrefixes(text: String): String {
        return text
            .removePrefix("Bản dịch:")
            .removePrefix("Dịch:")
            .removePrefix("Translation:")
            .trim()
            .trim('"', '“', '”', '\'')
    }

    private fun replaceStandaloneBan(text: String, addressee: String): String {
        if (addressee.isBlank() || addressee == "bạn") return text
        val avoidFollowing = setOf(
            "gái", "trai", "bè", "học", "cùng", "thân", "tình", "đời", "ấy"
        )
        val tokens = text.split(" ")
        val sb = StringBuilder()
        for (i in tokens.indices) {
            val token = tokens[i]
            val lower = token.lowercase().trim(',', '.', '!', '?', ';', ':')
            val trailing = token.substring(lower.length)
            val leading = token.substring(0, token.length - lower.length - trailing.length)
            val next = tokens.getOrNull(i + 1)?.lowercase()?.trim(',', '.', '!', '?', ';', ':').orEmpty()

            if (lower == "bạn" && next !in avoidFollowing) {
                sb.append(leading).append(addressee).append(trailing)
            } else {
                sb.append(token)
            }
            if (i < tokens.lastIndex) sb.append(" ")
        }
        return sb.toString()
    }
}
