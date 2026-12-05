package io.github.nooobkevin.jpoffline

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs

internal data class TranslatedRow(val index: Int, val text: String)

internal fun mapLiteRows(
    source: List<OcrLine>, paragraphs: List<OcrParagraph>, plan: LiteTextPlan, translated: List<String>,
): List<TranslatedRow> = mapParagraphRows(source, paragraphs,
    translated.mapIndexed { index, text -> if (plan.hasTranslation(index)) text else "" })

private fun String.splitsNumericToken(boundary: Int): Boolean {
    val before = getOrNull(boundary - 1) ?: return false
    val after = getOrNull(boundary) ?: return false
    val punctuation = ".,:，．：-/－／–—"
    return (before.isDigit() && (after.isDigit() || after in "%％")) ||
        (before in "￥¥$€£" && after.isDigit()) ||
        (before in punctuation && after.isDigit() && getOrNull(boundary - 2)?.isDigit() == true) ||
        (before.isDigit() && after in punctuation && getOrNull(boundary + 1)?.isDigit() == true)
}

internal fun mapParagraphRows(
    source: List<OcrLine>,
    paragraphs: List<OcrParagraph>,
    translations: List<String>,
): List<TranslatedRow> = buildList {
    require(paragraphs.size == translations.size)
    for ((paragraph, translated) in paragraphs.zip(translations)) {
        val rows = paragraph.rows
        if (translated.isBlank()) continue
        if (rows.size == 1) {
            add(TranslatedRow(rows.single(), translated))
            continue
        }
        val text = translated.trim()
        val weights = rows.map { index ->
            source[index].text.count { !it.isWhitespace() && !it.isLowSurrogate() }.coerceAtLeast(1)
        }
        val total = weights.sum()
        val breaks = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(text) }
        val positions = buildList {
            var boundary = breaks.first()
            while (boundary != BreakIterator.DONE) {
                if (!text.splitsNumericToken(boundary)) add(boundary)
                boundary = breaks.next()
            }
        }
        val enoughSegments = positions.size > rows.size
        val codePoints = IntArray(positions.size)
        for (index in 1 until positions.size) {
            codePoints[index] = codePoints[index - 1] + text.codePointCount(positions[index - 1], positions[index])
        }
        var prior = 0
        var weight = 0
        for ((offset, row) in rows.withIndex()) {
            weight += weights[offset]
            val split = if (offset == rows.lastIndex) positions.lastIndex else {
                val target = codePoints.last().toDouble() * weight / total
                val first = prior + if (enoughSegments) 1 else 0
                val last = positions.lastIndex - if (enoughSegments) rows.lastIndex - offset else 0
                (first..last).minBy { abs(codePoints[it] - target) }
            }
            add(TranslatedRow(row, text.substring(positions[prior], positions[split]).trim()))
            prior = split
        }
    }
}
