package com.vtranslate.live.data

/**
 * Bộ làm sạch OCR siêu nhẹ, tất định (không dùng bộ nhớ ngữ cảnh để tránh trả nhầm câu cũ):
 * - Sửa các lỗi nhầm ký tự Hán phổ biến của OCR
 * - Gộp khoảng trắng thừa giữa các chữ Hán
 * - Cắt rác giao diện / dấu câu lạ
 * - Chuẩn hóa bản dịch đầu ra
 */
object NarrowContextEngine {

    private val ocrFixes = listOf(
        "己经" to "已经",
        "末来" to "未来",
        "他门" to "他们",
        "找们" to "我们",
        "甚致" to "甚至",
        "因该" to "应该",
        "在见" to "再见",
        "以经" to "已经",
        "呌" to "叫",
        "旳" to "的",
        "冭" to "太",
        "厛" to "听",
        "曰" to "日",
        "囗" to "口",
        "伱" to "你",
        "妳" to "你",
        "锝" to "得",
        "啲" to "的",
        "嘅" to "的",
        "唔" to "不",
        "冇" to "没"
    )

    private val uiNoisePhrases = listOf(
        "kéo di chuyển",
        "đổi cỡ",
        "để lưu",
        "v-translate",
        "đang dịch",
        "chưa dịch",
        "không dịch",
        "đã lưu vùng",
        "khóa xuyên chạm"
    )

    private val cjkBetweenSpaces = Regex("(?<=[\\u4e00-\\u9fff])\\s+(?=[\\u4e00-\\u9fff])")
    private val multiSpaceRegex = Regex("\\s+")
    private val leadingTrailingJunk = charArrayOf(
        ' ', '\t', '\n', '\r', '.', ',', '。', '，', '、', '!', '！', '?', '？',
        ':', '：', ';', '；', '-', '—', '_', '|', '~', '`', '"', '\'', '“', '”', '‘', '’',
        '(', ')', '（', '）', '[', ']', '【', '】', '·', '•'
    )

    fun isUiNoise(line: String): Boolean {
        val lower = line.lowercase()
        for (noise in uiNoisePhrases) {
            if (lower.contains(noise)) return true
        }
        return false
    }

    fun cleanOcrText(raw: String): String {
        if (raw.isBlank()) return ""
        var out = raw.trim()

        // Bỏ dòng rác UI nếu có
        if (isUiNoise(out)) return ""

        // Sửa lỗi ký tự Hán hay gặp
        for ((wrong, right) in ocrFixes) {
            out = out.replace(wrong, right)
        }

        // Gộp chữ Hán bị tách rời bởi khoảng trắng
        out = cjkBetweenSpaces.replace(out, "")
        out = multiSpaceRegex.replace(out, " ")
        out = out.trim(*leadingTrailingJunk)

        if (out.isBlank()) return ""

        val cjkCount = out.count { it.code in 0x4E00..0x9FFF }
        val letterCount = out.count { it.isLetter() }

        // Nếu là tiếng Trung/Nhật/Hàn thì phải có ít nhất 2 chữ Hán
        if (letterCount > 0 && cjkCount in 1..1 && out.length <= 2) {
            return ""
        }
        if (!out.any { it.isLetter() }) return ""

        return out
    }

    fun sanitizeTranslation(raw: String): String {
        var s = raw.trim()
        s = s.removePrefix("Bản dịch:")
            .removePrefix("Bản dịch tiếng Việt:")
            .removePrefix("Dịch:")
            .removePrefix("Translation:")
            .trim()
        s = s.trim('"', '“', '”', '\'', '`')
        s = multiSpaceRegex.replace(s, " ")
        return s.trim()
    }
}
