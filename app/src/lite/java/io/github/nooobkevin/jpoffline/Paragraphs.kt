package io.github.nooobkevin.jpoffline

import kotlin.math.abs

internal data class OcrParagraph(val line: OcrLine, val rows: List<Int>, val vertical: Boolean)

private data class ParagraphRow(val index: Int, val line: OcrLine, val box: ImageRect?, val vertical: Boolean) {
    val logical get() = box?.let {
        if (vertical) ImageRect(it.top, -it.right, it.bottom, -it.left) else it
    }
}

private val terminal = setOf('。', '！', '？', '!', '?', '」', '』')
private val listPrefix = Regex("""^(?:[・●○◆■※•◦]|[-–—][\s　]|[0-9０-９]{1,3}[.)．）][\s　])""")
private const val ValueUnit = """(?:円|時|分|秒|個|本|枚|人|点|[％%]|kg|mg|g|m[Ll]|[Ll]|km|cm|mm|m)"""
private val valueEnd = Regex("""[0-9０-９]\s*(?:$ValueUnit)?(?:\s*(?:[（(]税込[）)]|税込))?$""")
private val standaloneValue = Regex("""^[￥¥$€£＋+]?[0-9０-９][0-9０-９.,，．:/：／\-－ー ]*(?:$ValueUnit|税込)?$""")
private const val ContinuationEnd = """(?:$|で(?:す|した)|まで|[、。！？!?）)])"""
private const val QuantifiedProse = """[\p{IsHan}\p{IsHiragana}\p{IsKatakana}](?:は|が|を|に|で|の|へ|と|も|約)"""
private val quantifiedProseEnd = Regex("""$QuantifiedProse[0-9０-９]+$""")
private val measurementStart = Regex("""^(?:kg|mg|g|m[Ll]|[Ll]|km|cm|mm|m)(?![A-Za-z])""")
private val counterContinuation = Regex("""^(?:名|台|冊|匹|歳|号|円|時|分|秒|個|本|枚|人|点)$ContinuationEnd""")
private val minuteContinuation = Regex("""^[:：][0-5０-５][0-9０-９](?:$|まで|から|[、。！？!?～〜－-])""")
private val proseHourEnd = Regex("""$QuantifiedProse(?:[01０１]?[0-9０-９]|[2２][0-3０-３])$""")
private val ordinalEnd = Regex("""(?:^|[^\p{IsHan}\p{IsHiragana}\p{IsKatakana}0-9０-９])第[0-9０-９]+$""")
private val ordinalContinuation = Regex("""^(?:会場|章|節|条|回|部|号)$ContinuationEnd""")
private val labeledValue = Regex("""^[\p{IsHan}\p{IsHiragana}\p{IsKatakana}ー]{1,10}\s*[:：]\s*\S""")
private val kanjiModifier = Regex("""^\p{IsHan}{4,8}$""")
private val kanaModifier = Regex("""^(?:[\p{IsKatakana}ー]{4,8}|[おご](?:\p{IsHan}\p{IsHiragana}{0,3}){2,4})$""")
private val institutionNoun = Regex("""^\p{IsHan}{2}[館園所院堂局署庁]$""")
private val serviceNoun = Regex("""^\p{IsHan}[付約口]$""")
private val proseTail = Regex("""(?:は|が|を|に|で|の|へ|と|も|て|まで|から|ます|です)$""")
private val taxContinuation = Regex("""(?i)^(?:tax(?:es)? (?:not )?(?:included|excluded)|(?:including|excluding) tax)\b""")

private fun Char.isJapanese() = this in '\u3040'..'\u30ff' || this in '\u3400'..'\u9fff'
private fun Char.isLatinLetter() = this in 'A'..'Z' || this in 'a'..'z' ||
    this in 'Ａ'..'Ｚ' || this in 'ａ'..'ｚ'

private fun numericWrap(before: String, after: String): Boolean {
    val end = before.last()
    return if (after.first().isDigit()) {
        end in "￥¥$€£" || (end in ",，.．:：/／-－" && before.getOrNull(before.lastIndex - 1)?.isDigit() == true)
    } else end.isDigit() && (after.first() in "%％" ||
        (measurementStart.containsMatchIn(after) &&
            (standaloneValue.matches(before) || quantifiedProseEnd.containsMatchIn(before))))
}

private fun shortLabel(text: String): Boolean {
    val label = text.trimEnd(':', '：')
    return label.isNotEmpty() && label.length <= 10 && label.all(Char::isJapanese) &&
        label.none { it in "、。？！「」『』" } && !proseTail.containsMatchIn(label)
}

private fun textContinuation(before: String, after: String): Boolean =
    before.last().isDigit() &&
        ((quantifiedProseEnd.containsMatchIn(before) && counterContinuation.containsMatchIn(after)) ||
            (proseHourEnd.containsMatchIn(before) && minuteContinuation.containsMatchIn(after)) ||
            (ordinalEnd.containsMatchIn(before) && ordinalContinuation.containsMatchIn(after)))

private fun compoundContinuation(before: String, after: String): Boolean =
    (kanjiModifier.matches(before) && institutionNoun.matches(after)) ||
        (kanaModifier.matches(before) && serviceNoun.matches(after))

private fun joinRows(before: String, after: String): String {
    val end = before.last()
    val start = after.first()
    val space = !numericWrap(before, after) && (
        (start.isLatinLetter() && (end.isLatinLetter() || end.isDigit() ||
            (end in ".,;:" && before.getOrNull(before.lastIndex - 1)?.isLatinLetter() == true))) ||
            (end.isLatinLetter() && start.isDigit())
        )
    return before + (if (space) " " else "") + after
}

private fun ImageRect.union(other: ImageRect) = ImageRect(
    minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
)

private fun appendable(first: ParagraphRow, last: ParagraphRow, next: ParagraphRow): Boolean {
    if (last.line.block == null || last.line.block != next.line.block || last.vertical != next.vertical) return false
    val anchor = first.logical ?: return false
    val previous = last.logical ?: return false
    val current = next.logical ?: return false
    val font = previous.size.height
    if (current.size.height !in (font * .75f)..(font * 1.33f)) return false
    if (current.size.height !in (anchor.size.height * .75f)..(anchor.size.height * 1.33f)) return false
    val gap = current.top - previous.bottom
    val across = current.left - previous.right
    val columnFragment = last.vertical && abs(current.top - previous.top) <= font * .28f &&
        across in (-font * .12f)..(font * .65f)
    val aligned = abs(current.left - anchor.left) <= anchor.size.height * .65f &&
        previous.right - current.left >= minOf(font, current.size.width * .7f) &&
        gap in (-font * .20f)..(font * .85f)
    if (!columnFragment && !aligned) return false
    val before = last.line.text
    val after = next.line.text
    if (before.last() in terminal || listPrefix.containsMatchIn(after) || labeledValue.containsMatchIn(after)) return false
    if (numericWrap(before, after)) return true
    if (listPrefix.containsMatchIn(before)) return false
    if (textContinuation(before, after)) return true
    if (valueEnd.containsMatchIn(before) &&
        !(before.first().isLatinLetter() && taxContinuation.containsMatchIn(after))) return false
    if (current.size.width <= previous.size.width && compoundContinuation(before, after)) return true
    return columnFragment || !shortLabel(before) || !shortLabel(after)
}

private fun logicalBands(rows: List<ParagraphRow>): List<List<ParagraphRow>> {
    val byTop = rows.sortedWith(compareBy({ it.logical?.top ?: Float.MAX_VALUE }, { it.index }))
    val bands = mutableListOf<MutableList<ParagraphRow>>()
    for (row in byTop) {
        val start = bands.lastOrNull()?.first()?.logical
        val box = row.logical
        if (start != null && box != null && box.top - start.top <= minOf(start.size.height, box.size.height) * .28f) {
            bands.last().add(row)
        } else bands.add(mutableListOf(row))
    }
    return bands.map { band -> band.sortedWith(compareBy({ it.logical?.left ?: Float.MAX_VALUE }, { it.index })) }
}

private fun priceColumnRows(bands: List<List<ParagraphRow>>): Set<Int> = buildSet {
    for (band in bands) for ((item, value) in band.zipWithNext()) {
        val itemBox = item.box ?: continue
        val valueBox = value.box ?: continue
        if (itemBox.right <= valueBox.left && !standaloneValue.matches(item.line.text) &&
            standaloneValue.matches(value.line.text)) {
            add(item.index)
            add(value.index)
        }
    }
}

internal fun groupParagraphs(lines: List<OcrLine>): List<OcrParagraph> {
    val rows = lines.mapIndexedNotNull { index, line ->
        val text = correctOcrText(line.text.trim())
        if (text.isEmpty()) return@mapIndexedNotNull null
        val box = line.region?.bounds?.takeIf { it.size.width > 0 && it.size.height > 0 }
        val vertical = box != null && box.size.height >= box.size.width * 1.55f && text.count(Char::isJapanese) >= 2
        ParagraphRow(index, line.copy(text = text), box, vertical)
    }
    fun group(ordered: List<ParagraphRow>, keepSeparate: Set<Int> = emptySet()): List<OcrParagraph> {
        val groups = mutableListOf<MutableList<ParagraphRow>>()
        for (row in ordered) {
            val prior = groups.lastOrNull {
                it.size < 8 && row.index !in keepSeparate && it.last().index !in keepSeparate &&
                    appendable(it.first(), it.last(), row) &&
                    it.sumOf { member -> member.line.text.length } + row.line.text.length <= 640
            }
            if (prior != null) {
                prior.add(row)
            } else groups.add(mutableListOf(row))
        }
        return groups.map { members ->
            val first = members.first()
            if (members.size == 1) return@map OcrParagraph(first.line, listOf(first.index), first.vertical)
            val text = members.map { it.line.text }.reduce(::joinRows)
            val box = members.mapNotNull(ParagraphRow::box).reduceOrNull(ImageRect::union)
            val line = if (box == null) first.line.copy(text = text) else first.line.copy(
                text = text, left = box.left.toInt(), top = box.top.toInt(), bottom = box.bottom.toInt(),
                region = box.quad(), sourceRows = members.size,
            )
            OcrParagraph(line, members.map(ParagraphRow::index), first.vertical)
        }
    }
    val horizontalBands = logicalBands(rows.filterNot(ParagraphRow::vertical))
    val horizontal = group(horizontalBands.flatten(), priceColumnRows(horizontalBands))
    val vertical = group(logicalBands(rows.filter(ParagraphRow::vertical)).flatten())
    var nextVertical = 0
    return buildList {
        for (paragraph in horizontal) {
            while (nextVertical < vertical.size && vertical[nextVertical].line.top <= paragraph.line.top) {
                add(vertical[nextVertical++])
            }
            add(paragraph)
        }
        addAll(vertical.drop(nextVertical))
    }
}
