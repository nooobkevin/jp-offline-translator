package io.github.nooobkevin.jpoffline

import kotlin.math.abs

internal data class OcrParagraph(val line: OcrLine, val rows: List<Int>, val vertical: Boolean)

private data class ParagraphRow(val index: Int, val line: OcrLine, val box: ImageRect?, val vertical: Boolean) {
    val logical get() = box?.let {
        if (vertical) ImageRect(it.top, -it.right, it.bottom, -it.left) else it
    }
}

private val terminal = setOf('。', '！', '？', '!', '?', '」', '』')
private val listPrefix = Regex("""^(?:[・●○◆■※]|[0-9０-９]{1,3}[.)．）]\s)""")
private val standaloneValue = Regex("""^[￥¥$€£＋+]?[0-9０-９][0-9０-９.,，．:/：／\-－ー ]*(?:円|時|分|秒|税込|kg|g|ml|mL|km|cm|m|%)?$""")

private fun Char.isJapanese() = this in '\u3040'..'\u30ff' || this in '\u3400'..'\u9fff'
private fun Char.isLatinLetter() = this in 'A'..'Z' || this in 'a'..'z' ||
    this in 'Ａ'..'Ｚ' || this in 'ａ'..'ｚ'

private fun joinRows(before: String, after: String): String {
    val space = after.first().isLatinLetter() && (before.last().isLatinLetter() ||
        (before.last() in ".,;:" && before.getOrNull(before.lastIndex - 1)?.isLatinLetter() == true))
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
    if (last.vertical && abs(current.top - previous.top) <= font * .28f && across in (-font * .12f)..(font * .65f)) {
        return last.line.text.last() !in terminal
    }
    if (last.line.text.last() in terminal || listPrefix.containsMatchIn(next.line.text)) return false
    if (last.line.text.last() !in ",，.．:：/-－" &&
        standaloneValue.matches(last.line.text) && standaloneValue.matches(next.line.text)) return false
    return abs(current.left - anchor.left) <= anchor.size.height * .65f &&
        previous.right - current.left >= minOf(font, current.size.width * .7f) &&
        gap in (-font * .20f)..(font * .85f)
}

private fun logicalOrder(rows: List<ParagraphRow>): List<ParagraphRow> {
    val byTop = rows.sortedWith(compareBy({ it.logical?.top ?: Float.MAX_VALUE }, { it.index }))
    val bands = mutableListOf<MutableList<ParagraphRow>>()
    for (row in byTop) {
        val start = bands.lastOrNull()?.first()?.logical
        val box = row.logical
        if (start != null && box != null && box.top - start.top <= minOf(start.size.height, box.size.height) * .28f) {
            bands.last().add(row)
        } else bands.add(mutableListOf(row))
    }
    return bands.flatMap { band -> band.sortedWith(compareBy({ it.logical?.left ?: Float.MAX_VALUE }, { it.index })) }
}

internal fun groupParagraphs(lines: List<OcrLine>): List<OcrParagraph> {
    val rows = lines.mapIndexedNotNull { index, line ->
        val text = correctOcrText(line.text.trim())
        if (text.isEmpty()) return@mapIndexedNotNull null
        val box = line.region?.bounds?.takeIf { it.size.width > 0 && it.size.height > 0 }
        val vertical = box != null && box.size.height >= box.size.width * 1.55f && text.count(Char::isJapanese) >= 2
        ParagraphRow(index, line.copy(text = text), box, vertical)
    }
    fun group(ordered: List<ParagraphRow>): List<OcrParagraph> {
        val groups = mutableListOf<MutableList<ParagraphRow>>()
        for (row in ordered) {
            val prior = groups.lastOrNull {
                it.size < 8 && appendable(it.first(), it.last(), row) &&
                    it.sumOf { member -> member.line.text.length } + row.line.text.length <= 640
            }
            if (prior != null) {
                prior.add(row)
            } else groups.add(mutableListOf(row))
        }
        return groups.map { members ->
            val first = members.first()
            val text = members.map { it.line.text }.reduce(::joinRows)
            val box = members.mapNotNull(ParagraphRow::box).reduceOrNull(ImageRect::union)
            val line = if (box == null) first.line.copy(text = text) else first.line.copy(
                text = text, left = box.left.toInt(), top = box.top.toInt(), bottom = box.bottom.toInt(),
                region = box.quad(), sourceRows = members.size,
            )
            OcrParagraph(line, members.map(ParagraphRow::index), first.vertical)
        }
    }
    val horizontal = group(logicalOrder(rows.filterNot(ParagraphRow::vertical)))
    val vertical = group(logicalOrder(rows.filter(ParagraphRow::vertical)))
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
