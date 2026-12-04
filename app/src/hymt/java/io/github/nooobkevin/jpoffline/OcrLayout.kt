package io.github.nooobkevin.jpoffline

import kotlin.math.abs

private val listStart = Regex("""^(?:[・●○◆■※＊*]|[0-9０-９]{1,3}[.)．）:：]\s|[①-⑳])""")
private val rowNumber = Regex("""[0-9０-９￥¥$€£]|円\s*$""")
private val sentenceEnd = Regex("""[。！？.!?」』]$""")

internal data class OcrUnit(val line: OcrLine, val rows: List<Int>)

internal fun layoutOcr(lines: List<OcrLine>, image: ImageSize): List<OcrUnit> {
    val ordered = orderOcrLines(lines)
    val positioned = ordered.mapNotNull { line -> line.region?.bounds }.filter { it.size.height > 0 }
    val height = positioned.map { it.size.height }.sorted().let { it.getOrNull(it.size / 2) } ?: 1f
    val margin = maxOf(2f, image.width * .015f)
    val edge = image.width * .045f
    fun clipped(box: ImageRect) = box.left <= margin || box.right >= image.width - margin
    fun nearEdge(box: ImageRect) = box.left <= edge || box.right >= image.width - edge
    val anchors = ordered.mapNotNull { line ->
        line.region?.bounds?.takeIf {
            !clipped(it) && line.text.trim().length >= 7 && it.size.width >= maxOf(4 * height, image.width * .09f)
        }
    }
    val kept = mutableListOf<OcrUnit>()
    for ((index, line) in ordered.withIndex()) {
        val box = line.region?.bounds
        val text = line.text.trim()
        if (box != null && anchors.size >= 3) {
            val inside = anchors.any { anchor ->
                box.right >= anchor.left - height && box.left <= anchor.right + height
            }
            if (!inside && (clipped(box) || (nearEdge(box) && (text.length <= 6 || skipImageLine(text))))) continue
        }
        val duplicate = box != null && !rowNumber.containsMatchIn(text) && kept.any { prior ->
            val priorBox = prior.line.region?.bounds
            prior.line.text == text && priorBox != null &&
                abs(priorBox.left - box.left) < height &&
                abs(priorBox.top - box.top) < height * .6f
        }
        if (!duplicate) kept += OcrUnit(line.copy(text = correctOcrText(text)), listOf(index))
    }
    if (kept.isEmpty()) return ordered.mapIndexed { index, line -> OcrUnit(line, listOf(index)) }

    val blockWidths = kept.groupBy { it.line.block }.mapValues { (_, rows) ->
        rows.maxOf { it.line.region?.bounds?.size?.width ?: 0f }
    }
    val paragraphs = mutableListOf<OcrUnit>()
    var previous: OcrLine? = null
    fun independent(text: String) = text.length < 5 || listStart.containsMatchIn(text) ||
        rowNumber.containsMatchIn(text) || skipImageLine(text)
    for (unit in kept) {
        val line = unit.line
        val box = line.region?.bounds
        val prior = previous
        val priorBox = prior?.region?.bounds
        val group = paragraphs.lastOrNull()
        val gap = if (box != null && priorBox != null) box.top - priorBox.bottom else Float.POSITIVE_INFINITY
        if (group != null && box != null && priorBox != null && line.block != null && prior.block == line.block &&
            !independent(prior.text) && !independent(line.text) && !sentenceEnd.containsMatchIn(prior.text) &&
            priorBox.size.width >= blockWidths.getValue(line.block) * .78f &&
            abs(box.left - priorBox.left) <= height * .7f && gap in (-height * .2f)..(height * .75f) &&
            group.rows.size < 4 && group.line.text.length + line.text.length <= 140
        ) {
            val bounds = checkNotNull(group.line.region).bounds
            val joined = ImageRect(minOf(bounds.left, box.left), minOf(bounds.top, box.top),
                maxOf(bounds.right, box.right), maxOf(bounds.bottom, box.bottom))
            val separator = if (prior.text.last().code < 128 || line.text.first().code < 128) " " else ""
            paragraphs[paragraphs.lastIndex] = OcrUnit(
                group.line.copy(text = group.line.text + separator + line.text,
                    left = joined.left.toInt(), top = joined.top.toInt(), bottom = joined.bottom.toInt(),
                    region = joined.quad(), sourceRows = group.rows.size + 1),
                group.rows + unit.rows,
            )
        } else {
            paragraphs += unit
        }
        previous = line
    }
    return paragraphs
}

private val extensionMisread = Regex("""(内線(?:番号)?[：:\s"'「“]*)[gｇ](?=[\s。．」"'”）)]|$)""")

internal fun correctOcrText(text: String): String =
    extensionMisread.replace(text) { it.groupValues[1] + "9" }
