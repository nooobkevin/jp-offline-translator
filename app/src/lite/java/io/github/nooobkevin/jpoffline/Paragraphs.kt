package io.github.nooobkevin.jpoffline

import kotlin.math.abs

internal data class OcrParagraph(
    val line: OcrLine, val rows: List<Int>, val vertical: Boolean,
    val source: LiteTextSource = LiteTextSource(line.text),
)

private data class ParagraphRow(
    val index: Int, val line: OcrLine, val box: ImageRect?, val vertical: Boolean, val script: RowScript,
) {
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
private val kanaModifier = Regex("""^(?:[\p{IsKatakana}ー]{4,8}|[おご](?:\p{IsHan}\p{IsHiragana}{0,3}){1,3}\p{IsHan}\p{IsHiragana}{0,2}[せみ])$""")
private val institutionNoun = Regex("""^\p{IsHan}{2}[館園]$""")
private val headingEnd = Regex("""(?:料金|時間|案内|展示)$""")
private val serviceNoun = Regex("""^\p{IsHan}[付約]$""")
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
    (kanjiModifier.matches(before) && !headingEnd.containsMatchIn(before) && institutionNoun.matches(after)) ||
        (kanaModifier.matches(before) && serviceNoun.matches(after))

private fun rowSeparator(before: String, after: String): String {
    val end = before.last()
    val start = after.first()
    val space = !numericWrap(before, after) && (
        (start.isLatinLetter() && (end.isLatinLetter() || end.isDigit() ||
            (end in ".,;:" && before.getOrNull(before.lastIndex - 1)?.isLatinLetter() == true))) ||
            (end.isLatinLetter() && start.isDigit())
        )
    return if (space) " " else ""
}

private fun ImageRect.union(other: ImageRect) = ImageRect(
    minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
)

private fun fillsColumn(last: ParagraphRow, next: ParagraphRow, blockRows: List<ParagraphRow>): Boolean {
    val previous = last.logical ?: return false
    val font = previous.size.height
    val columnRight = blockRows.asSequence().filter { row ->
        row.index != last.index && row.index != next.index && row.vertical == last.vertical &&
            row.script == RowScript.Japanese && !shortLabel(row.line.text) &&
            !listPrefix.containsMatchIn(row.line.text) && !labeledValue.containsMatchIn(row.line.text)
    }.mapNotNull(ParagraphRow::logical).filter { box ->
        abs(box.left - previous.left) <= font * .30f &&
            abs(box.top - previous.top) in (font * .75f)..(font * 4f) &&
            box.size.height in (font * .75f)..(font * 1.33f)
    }.maxOfOrNull(ImageRect::right) ?: return false
    return columnRight - previous.right in (font * .25f)..(font * .75f)
}

private fun appendable(first: ParagraphRow, last: ParagraphRow, next: ParagraphRow, blockRows: List<ParagraphRow>): Boolean {
    if (last.vertical != next.vertical) return false
    val crossBlock = last.line.block == null || last.line.block != next.line.block
    if (crossBlock && (last.script != RowScript.Japanese || next.script != RowScript.Japanese || last.vertical)) return false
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
    if (crossBlock) return gap in 0f..(font * .45f) &&
        abs(current.left - anchor.left) <= font * .30f &&
        !listPrefix.containsMatchIn(before) && before.length >= 8 && after.length >= 5 &&
        current.size.width <= previous.size.width * 1.15f && proseTail.containsMatchIn(before) &&
        (after.last() in terminal || proseTail.containsMatchIn(after))
    if (last.script == RowScript.Other && next.script == RowScript.Other && !numericWrap(before, after)) return false
    if (numericWrap(before, after)) return true
    if (listPrefix.containsMatchIn(before)) return false
    if (textContinuation(before, after)) return true
    if (valueEnd.containsMatchIn(before) &&
        !(before.first().isLatinLetter() && taxContinuation.containsMatchIn(after))) return false
    if (last.script != RowScript.Japanese || next.script != RowScript.Japanese) return false
    if (compoundContinuation(before, after)) {
        return gap in 0f..(font * .45f) && abs(current.left - previous.left) <= font * .30f &&
            current.size.width <= previous.size.width * .80f && fillsColumn(last, next, blockRows)
    }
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
        val script = line.text.rowScript()
        val text = if (script == RowScript.Latin) line.text else normalizeJapaneseOcr(line.liteTextSource(trim = true).mtSubstring())
        if (text.isBlank()) return@mapIndexedNotNull null
        val box = line.region?.bounds?.takeIf { it.size.width > 0 && it.size.height > 0 }
        val vertical = box != null && box.size.height >= box.size.width * 1.55f && text.count(Char::isJapanese) >= 2
        ParagraphRow(index, line.copy(text = text), box, vertical, script)
    }
    val blockRows = rows.groupBy { it.line.block }
    fun group(bands: List<List<ParagraphRow>>, keepSeparate: Set<Int> = emptySet(), columns: Boolean = false): List<OcrParagraph> {
        val groups = mutableListOf<MutableList<ParagraphRow>>()
        fun canJoin(group: List<ParagraphRow>, row: ParagraphRow): Boolean =
            group.size < 8 && row.index !in keepSeparate && group.last().index !in keepSeparate &&
                appendable(group.first(), group.last(), row, blockRows[row.line.block].orEmpty()) &&
                group.sumOf { it.line.text.length } + row.line.text.length <= 640
        var precedingBand = emptyList<MutableList<ParagraphRow>>()
        var olderBand = emptyList<MutableList<ParagraphRow>>()
        var precedingRows = emptyList<ParagraphRow>()
        for (band in bands) {
            val candidates = (precedingBand + olderBand).toMutableList()
            val active = band.map { row ->
                val prior = if (!columns) groups.lastOrNull { canJoin(it, row) } else {
                    fun openColumn(group: List<ParagraphRow>): Boolean {
                        if (group in precedingBand) return true
                        val anchor = group.first().logical ?: return false
                        val current = row.logical ?: return false
                        val left = minOf(anchor.left, current.left)
                        val right = maxOf(anchor.right, current.right)
                        return precedingRows.none { middle -> middle.logical?.let { it.left < right && it.right > left } != false }
                    }
                    candidates.asSequence().filter { canJoin(it, row) && openColumn(it) }.minByOrNull {
                        abs(it.last().logical!!.left - row.logical!!.left)
                    }
                }
                if (prior != null) {
                    candidates.remove(prior)
                    prior.apply { add(row) }
                } else mutableListOf(row).also(groups::add)
            }
            olderBand = precedingBand.filter { it in candidates }
            precedingBand = active
            precedingRows = band
        }
        return groups.map { members ->
            val first = members.first()
            if (members.size == 1) {
                return@map OcrParagraph(first.line, listOf(first.index), first.vertical, lines[first.index].liteTextSource())
            }
            val text = members.map { it.line.text }.reduce { before, after ->
                before + rowSeparator(before, after) + after
            }
            val source = members.zipWithNext().fold(lines[first.index].liteTextSource(trim = true)) { input, (previous, next) ->
                input.join(lines[next.index].liteTextSource(trim = true),
                    rowSeparator(previous.line.text, next.line.text))
            }
            val box = members.mapNotNull(ParagraphRow::box).reduceOrNull(ImageRect::union)
            val line = if (box == null) first.line.copy(text = text) else first.line.copy(
                text = text, left = box.left.toInt(), top = box.top.toInt(), bottom = box.bottom.toInt(),
                region = box.quad(), sourceRows = members.size,
            )
            OcrParagraph(line, members.map(ParagraphRow::index), first.vertical, source)
        }
    }
    val horizontalBands = logicalBands(rows.filterNot(ParagraphRow::vertical))
    val horizontal = group(horizontalBands, priceColumnRows(horizontalBands), columns = true)
    val vertical = group(logicalBands(rows.filter(ParagraphRow::vertical)))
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
