package io.github.nooobkevin.jpoffline

import java.text.Normalizer

internal enum class RowScript { Japanese, Latin, Mixed, Other }

internal fun Char.isJapaneseScript(): Boolean = this in '\u3400'..'\u4dbf' || this in '\u4e00'..'\u9fff' ||
    this in '\uf900'..'\ufaff' || this in '\u3041'..'\u309f' || this in '\u30a1'..'\u30fa' ||
    this in '\uff66'..'\uff9f' || this in "ー々ヽヾ"

internal fun String.rowScript(): RowScript {
    var japanese = false
    var latin = false
    for (char in this) {
        japanese = japanese || char.isJapaneseScript()
        latin = latin || (char.isLetter() && (char in 'A'..'Z' || char in 'a'..'z' ||
            Character.UnicodeScript.of(char.code) == Character.UnicodeScript.LATIN))
        if (japanese && latin) return RowScript.Mixed
    }
    return when {
        japanese -> RowScript.Japanese
        latin -> RowScript.Latin
        else -> RowScript.Other
    }
}

private val compatibilityWidth = Regex("""[！-～｡-ﾟ　￥]+""")
private val kanaSpace = Regex("""(?<=[\p{IsHiragana}\p{IsKatakana}ー])[ \t]+(?=[\p{IsHiragana}\p{IsKatakana}ー])""")
private val splitDigits = Regex("""(?<![\dA-Za-z])[0-9](?:[ \t]+[0-9]){2,}(?![ \t]*[0-9A-Za-z])""")
private val numericTilde = Regex("""(?<=\d)[〜～~](?=\d)""")
private val roomNumberO = Regex("""(?<![A-Za-z0-9])([0-9]+)[ \t]*[Oo][ \t]*([0-9]+)(?=\s*号室)""")
private val cardMisread = Regex("""カ[ \t]*一[ \t]*ド""")
private val latinSpan = Regex(
    """(?:[0-9０-９]+[./:_@+%&'’\-]*)?\p{IsLatin}[\p{IsLatin}\p{M}0-9０-９]*+(?:[ \t./:_@+%&'’\-]++[\p{IsLatin}\p{M}0-9０-９]++)*+""",
)

internal fun normalizeJapaneseOcr(raw: String): String {
    val text = correctOcrText(raw)
    val script = text.rowScript()
    if (script == RowScript.Latin) return text
    if (script == RowScript.Mixed) {
        val repaired = roomNumberO.replace(text) { hit -> "${hit.groupValues[1]}0${hit.groupValues[2]}" }
        return buildString {
            var start = 0
            for (hit in latinSpan.findAll(repaired)) {
                append(normalizeJapaneseOcr(repaired.substring(start, hit.range.first)))
                append(hit.value)
                start = hit.range.last + 1
            }
            append(normalizeJapaneseOcr(repaired.substring(start)))
        }
    }
    val width = compatibilityWidth.replace(text) {
        Normalizer.normalize(it.value, Normalizer.Form.NFKC)
    }
    return splitDigits.replace(numericTilde.replace(kanaSpace.replace(cardMisread.replace(width, "カード"), ""), "~")) { hit ->
        hit.value.filter(Char::isDigit)
    }.replace("エレベ一ター", "エレベーター")
}

internal data class LiteSpan(val text: String, val send: Boolean = false, val glossary: Boolean = false)

internal data class LiteTextPlan(val units: List<List<LiteSpan>>) {
    val requests = units.asSequence().flatten().filter(LiteSpan::send).map(LiteSpan::text).distinct().toList()

    fun restore(translations: List<String>): List<String> {
        require(requests.size == translations.size)
        val output = requests.zip(translations).toMap()
        return units.map { pieces -> pieces.joinToString("") { if (it.send) output.getValue(it.text) else it.text } }
    }

    fun hasTranslation(index: Int) = units[index].any { it.send || it.glossary }
}

internal fun planLiteText(lines: List<String>, chinese: Boolean): LiteTextPlan =
    LiteTextPlan(lines.map { text ->
        val script = text.rowScript()
        if (script != RowScript.Japanese && script != RowScript.Mixed) return@map listOf(LiteSpan(text))
        val normalized = normalizeJapaneseOcr(text)
        buildList {
            fun addJapanese(chunk: String) {
                val value = chunk.trim()
                if (value.isEmpty() || value.none(Char::isJapaneseScript)) {
                    if (chunk.isNotEmpty()) add(LiteSpan(chunk))
                    return
                }
                val start = chunk.indexOf(value)
                if (start > 0) add(LiteSpan(chunk.substring(0, start)))
                val preferred = if (chinese) chineseSignage(value) else null
                add(if (preferred != null) LiteSpan(preferred, glossary = true) else LiteSpan(value, send = true))
                val end = start + value.length
                if (end < chunk.length) add(LiteSpan(chunk.substring(end)))
            }
            var start = 0
            if (normalized.rowScript() == RowScript.Mixed) {
                for (span in latinSpan.findAll(normalized)) {
                    addJapanese(normalized.substring(start, span.range.first))
                    add(LiteSpan(span.value))
                    start = span.range.last + 1
                }
            }
            addJapanese(normalized.substring(start))
        }
    })
