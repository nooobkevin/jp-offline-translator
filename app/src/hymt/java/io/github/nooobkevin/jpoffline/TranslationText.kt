package io.github.nooobkevin.jpoffline

enum class Language(val label: String, val chineseName: String? = null) {
    English("English"),
    TraditionalChinese("Traditional Chinese", "繁体中文"),
    SimplifiedChinese("Simplified Chinese", "简体中文"),
    Japanese("Japanese"),
}

internal fun preferredLanguage(saved: String?): Language =
    Language.entries.firstOrNull { it.name == saved } ?: Language.SimplifiedChinese

data class TranslationRequest(val text: String, val target: Language, val polite: Boolean = false) {
    fun prompt(chunk: String): String = when {
        target.chineseName != null && polite ->
            "请将以下文本翻译为${target.chineseName}。\n注意翻译的风格要严格符合【礼貌】\n\n$chunk"
        target.chineseName != null ->
            "将以下文本翻译为${target.chineseName}，注意只需要输出翻译后的结果，不要额外解释：\n\n$chunk"
        polite ->
            "Please translate the following text into ${target.label}. " +
                "Note that the translation style must strictly conform to [polite]:\n\n$chunk"
        else ->
            "Translate the following text into ${target.label}. " +
                "Note that you should only output the translated result without any additional explanation:\n\n$chunk"
    }
}

private val japaneseRequest = Regex(
    """^how (?:do|can|should) i say\s+(.+?)\s+(?:(politely)\s+)?in japanese(?:\s+(politely))?\s*\??$""",
    RegexOption.IGNORE_CASE,
)

fun textRequest(text: String, selected: Language): TranslationRequest {
    val cleaned = text.trim()
    val match = japaneseRequest.matchEntire(cleaned) ?: return TranslationRequest(cleaned, selected)
    val phrase = match.groupValues[1].trim().let {
        val quoted = it.length >= 2 && (it.first() to it.last()) in
            setOf('\'' to '\'', '"' to '"', '‘' to '’', '“' to '”')
        if (quoted) it.substring(1, it.lastIndex).trim() else it
    }
    return TranslationRequest(
        phrase,
        Language.Japanese,
        polite = match.groups[2] != null || match.groups[3] != null,
    )
}

fun translationChunks(text: String, byteLimit: Int = 768): List<String> {
    require(byteLimit >= 4)
    return buildList {
        text.split(Regex("""\n[ \t]*\n""")).forEach { paragraph ->
            var start = 0
            while (start < paragraph.length) {
                var end = start
                var boundary = start
                var bytes = 0
                while (end < paragraph.length) {
                    val codePoint = paragraph.codePointAt(end)
                    val width = when {
                        codePoint <= 0x7f -> 1
                        codePoint <= 0x7ff -> 2
                        codePoint <= 0xffff -> 3
                        else -> 4
                    }
                    if (bytes + width > byteLimit) break
                    bytes += width
                    end += Character.charCount(codePoint)
                    if (Character.isWhitespace(codePoint) || codePoint in sentenceEnds) boundary = end
                }
                if (end < paragraph.length && boundary > start) end = boundary
                paragraph.substring(start, end).trim().takeIf(String::isNotEmpty)?.let(::add)
                start = end
            }
        }
    }
}

private val sentenceEnds = "。！？.!?；;".map(Char::code).toSet()
