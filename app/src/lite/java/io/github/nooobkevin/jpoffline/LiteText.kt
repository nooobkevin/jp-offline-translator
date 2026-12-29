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
private val kanaSpace = Regex("""(?<=[\p{IsHiragana}\p{IsKatakana}ーｦ-ﾟ])[ \t　]+(?=[\p{IsHiragana}\p{IsKatakana}ーｦ-ﾟ])""")
private val digitSpace = Regex("""(?<=[0-9０-９])[ \t　]+(?=[0-9０-９])""")
private val numericTilde = Regex("""(?<=\d)[〜～~](?=\d)""")
private val roomNumberO = Regex("""(?<![A-Za-z0-9])([0-9]+)[ \t]*[Oo][ \t]*([0-9]+)(?=\s*号室)""")
private val cardMisread = Regex("""カ[ \t]*一[ \t]*ド""")
private const val WebPrefix = """(?:https?://|www\.)"""
private const val Cpp = """[Cc]\+\+"""
private val latinSpan = Regex(
    """(?i:$WebPrefix[A-Z0-9._~:/?#\[\]@!${'$'}&'()*+,;=%-]*[A-Z0-9_~/#@%+=-])|(?<![\p{IsLatin}0-9])$Cpp|(?:[0-9０-９]+[./:_@+%&'’\-]*)?\p{IsLatin}[\p{IsLatin}\p{M}0-9０-９]*+(?:[ \t./:_@+%&'’\-]++(?!(?i:$WebPrefix)|$Cpp)[\p{IsLatin}\p{M}0-9０-９]++)*+""",
)
private val outputNumber = Regex(
    """[¥￥$＄€£＋+\-－]?[0-9０-９]+(?:[.,，．:/：／\-－～〜~–—][0-9０-９]+)*[%％]?""",
)

internal data class LiteTextSource(val text: String, val tightGaps: List<IntRange> = emptyList()) {
    fun mtSubstring(start: Int = 0, end: Int = text.length): String = buildString {
        var cursor = start
        for (gap in tightGaps) {
            if (gap.first < start || gap.last >= end) continue
            append(text, cursor, gap.first)
            cursor = gap.last + 1
        }
        append(text, cursor, end)
    }

    fun join(other: LiteTextSource, separator: String): LiteTextSource {
        val offset = text.length + separator.length
        return LiteTextSource(text + separator + other.text, tightGaps + other.tightGaps.map {
            (it.first + offset)..(it.last + offset)
        })
    }
}

internal fun OcrLine.liteTextSource(trim: Boolean = false): LiteTextSource {
    val raw = if (trim) text.trim() else text
    if (elements.size < 2) return LiteTextSource(raw)
    val candidateGaps = (kanaSpace.findAll(raw) + digitSpace.findAll(raw)).map { it.range }.toHashSet()
    if (candidateGaps.isEmpty()) return LiteTextSource(raw)
    val gaps = buildList {
        var end = 0
        var previous: OcrElement? = null
        for (element in elements) {
            if (element.text.isEmpty()) break
            val start = raw.indexOf(element.text, end)
            if (start < 0 || !raw.substring(end, start).isBlank()) break
            val gap = end until start
            val first = previous?.bounds
            val second = element.bounds
            if (gap in candidateGaps && first != null && second != null) {
                val height = minOf(first.size.height, second.size.height)
                val glyph = minOf(height, first.size.width / checkNotNull(previous).text.length,
                    second.size.width / element.text.length)
                val baselineDifference = kotlin.math.abs(first.bottom - second.bottom)
                if (glyph > 0 && second.left > first.left && baselineDifference <= height * .25f &&
                    second.left - first.right in (-glyph * .1f)..(glyph * .2f)) add(gap)
            }
            end = start + element.text.length
            previous = element
        }
    }
    return LiteTextSource(raw, gaps)
}

private fun protectedLatin(text: String): Sequence<MatchResult> {
    val roomRepairs = roomNumberO.findAll(text).map(MatchResult::range).toList()
    return latinSpan.findAll(text).filter { match ->
        roomRepairs.none { match.range.first >= it.first && match.range.last <= it.last }
    }
}

internal fun normalizeJapaneseOcr(raw: String): String {
    val text = correctOcrText(raw)
    val script = text.rowScript()
    if (script == RowScript.Latin) return text
    if (script == RowScript.Mixed) {
        val repaired = roomNumberO.replace(text) { hit -> "${hit.groupValues[1]}0${hit.groupValues[2]}" }
        return buildString {
            var start = 0
            for (hit in protectedLatin(repaired)) {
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
    return numericTilde.replace(cardMisread.replace(width, "カード"), "~").replace("エレベ一ター", "エレベーター")
}

internal data class LiteSpan(
    val text: String, val send: Boolean = false, val glossary: Boolean = false, val verbatim: Boolean = false,
)

internal data class LiteTextPlan(val units: List<List<LiteSpan>>) {
    val requests = units.asSequence().flatten().filter(LiteSpan::send).map(LiteSpan::text).distinct().toList()

    fun restore(translations: List<String>): List<String> {
        require(requests.size == translations.size)
        val output = requests.zip(translations).toMap()
        return units.map { pieces ->
            pieces.joinToString("") { piece ->
                val value = if (piece.send) output.getValue(piece.text) else piece.text
                if (piece.verbatim) value else outputNumber.replace(value) {
                    numericTilde.replace(Normalizer.normalize(it.value, Normalizer.Form.NFKC), "~")
                }
            }
        }
    }

    fun hasTranslation(index: Int) = units[index].any { it.send || it.glossary }
}

internal fun planLiteText(lines: List<String>, chinese: Boolean): LiteTextPlan =
    planLiteSources(lines.map { LiteTextSource(it) }, chinese)

internal fun planLiteSources(sources: List<LiteTextSource>, chinese: Boolean): LiteTextPlan =
    LiteTextPlan(sources.map { source ->
        val text = source.text
        val script = text.rowScript()
        if (script != RowScript.Japanese && script != RowScript.Mixed) {
            return@map listOf(LiteSpan(text, verbatim = script == RowScript.Latin))
        }
        buildList {
            fun addJapanese(from: Int, to: Int) {
                val chunk = text.substring(from, to)
                val value = chunk.trim()
                if (value.isEmpty() || value.none(Char::isJapaneseScript)) {
                    if (chunk.isNotEmpty()) add(LiteSpan(chunk))
                    return
                }
                val start = chunk.indexOf(value)
                if (start > 0) add(LiteSpan(chunk.substring(0, start)))
                val end = start + value.length
                val normalized = normalizeJapaneseOcr(source.mtSubstring(from + start, from + end))
                val preferred = if (chinese) chineseSignage(normalized) else null
                add(if (preferred != null) LiteSpan(preferred, glossary = true) else LiteSpan(normalized, send = true))
                if (end < chunk.length) add(LiteSpan(chunk.substring(end)))
            }
            var start = 0
            if (script == RowScript.Mixed) {
                for (span in protectedLatin(text)) {
                    addJapanese(start, span.range.first)
                    add(LiteSpan(span.value, verbatim = true))
                    start = span.range.last + 1
                }
            }
            addJapanese(start, text.length)
        }
    })

private val paragraphBreak = Regex("""(?:\r?\n[ \t]*){2,}""")

internal fun planTypedLiteText(text: String, chinese: Boolean): LiteTextPlan = planLiteText(buildList {
    var start = 0
    for (separator in paragraphBreak.findAll(text)) {
        add(text.substring(start, separator.range.first))
        add(separator.value)
        start = separator.range.last + 1
    }
    add(text.substring(start))
}, chinese)
