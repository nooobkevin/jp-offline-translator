package io.github.nooobkevin.jpoffline

import java.io.ByteArrayOutputStream
import java.text.Normalizer

private val symbolsAndNumbers = Regex("""[\p{N}\p{P}\p{S}\p{IsWhite_Space}]+""")
private val identifier = Regex("""#?(?=[a-z0-9._/#-]*\d)[a-z0-9]+(?:[._/#-][a-z0-9]+)*""", RegexOption.IGNORE_CASE)
private val dateOrTime = Regex(
    """(?:(?:\d{2,4}年\s*)?\d{1,2}月\s*\d{1,2}日|\d{2,4}[-./]\d{1,2}[-./]\d{1,2})(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?""",
)
private val currencyWithUnit =
    Regex("""(?:JPY|USD|EUR)\s*[+\-−]?\d[\d,.]*|[+\-−]?\d[\d,.]*\s*(?:円|JPY|USD|EUR)""", RegexOption.IGNORE_CASE)
private val detachedAmount = Regex("""[\s　]+[+\-−]?(?:[￥¥$€£]\s*[0-9０-９][0-9０-９,.，．]*|[0-9０-９][0-9０-９,.，．]*円)$""")
private val numberedRow = Regex("""(\d{1,3})[.、:．：]?[ \t]+(.+)""")
private val whitespace = Regex("\\s+")
private val spelledJapaneseNumber = Regex("[〇零一二三四五六七八九十百千万億兆]")
private fun isAnchor(index: Int) = index % 8 == 0

private fun preservesNumbers(source: String, output: String): Boolean {
    val expected = numberGroups(source)
    return expected == numberGroups(output) || (expected.isEmpty() && spelledJapaneseNumber.containsMatchIn(source))
}

internal fun skipImageLine(text: String): Boolean {
    val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
    return normalized.isEmpty() || symbolsAndNumbers.matches(normalized) ||
        identifier.matches(normalized) || dateOrTime.matches(normalized) ||
        currencyWithUnit.matches(normalized)
}

internal fun imageTokenCap(text: String): Int =
    (8 + 2 * text.codePointCount(0, text.length).coerceAtMost(252)).coerceAtLeast(16)

internal fun visibleFirst(lines: List<OcrLine>, viewport: ImageRect?): List<Int> =
    if (viewport == null) lines.indices.toList()
    else lines.indices.sortedBy { lines[it].region?.bounds?.intersect(viewport) == null }

internal data class ImagePrompt(val prefix: String, val body: String, val cap: Int)

internal data class ImageSegment(val index: Int, val part: Int)

internal data class ImageBatchPlan(
    val originals: Map<Int, String>,
    val untouched: Map<Int, String>,
    val parts: Map<Int, Int>,
    val amounts: Map<Int, String>,
    val batches: List<List<String>>,
    val copies: Map<String, List<ImageSegment>>,
)

internal fun imageBatchPlan(lines: List<OcrLine>, viewport: ImageRect?): ImageBatchPlan {
    val originals = linkedMapOf<Int, String>()
    val untouched = linkedMapOf<Int, String>()
    val parts = mutableMapOf<Int, Int>()
    val amounts = mutableMapOf<Int, String>()
    val copies = linkedMapOf<String, MutableList<ImageSegment>>()
    for (index in visibleFirst(lines, viewport)) {
        val text = lines[index].text.trim()
        if (text.isEmpty()) continue
        originals[index] = text
        if (skipImageLine(text)) {
            untouched[index] = text
            continue
        }
        val amount = detachedAmount.find(text)
        if (amount != null) amounts[index] = amount.value
        val chunks = translationChunks(text.removeSuffix(amount?.value.orEmpty()))
            .map { it.replace(whitespace, " ") }
        parts[index] = chunks.size
        chunks.forEachIndexed { part, chunk -> copies.getOrPut(chunk, ::mutableListOf).add(ImageSegment(index, part)) }
    }
    val batches = mutableListOf<MutableList<String>>()
    var bytes = 0
    for (chunk in copies.keys) {
        val size = chunk.encodeToByteArray().size + 6
        if (batches.isEmpty() || bytes + size > 1_200 || batches.last().size >= 48) {
            batches.add(mutableListOf())
            bytes = 0
        }
        batches.last().add(chunk)
        bytes += size
    }
    return ImageBatchPlan(originals, untouched, parts, amounts, batches, copies)
}

internal class ImageBatchReader(private val sources: List<String>, private val emit: (Int, String) -> Unit) {
    private val pending = ByteArrayOutputStream()
    private var next = 0
    private var invalid = false

    fun accept(bytes: ByteArray) {
        for (byte in bytes) {
            if (byte == '\n'.code.toByte()) readRow() else pending.write(byte.toInt())
        }
    }

    fun finish(hitLimit: Boolean): Boolean {
        if (!hitLimit) readRow()
        return !hitLimit && !invalid && next == sources.size
    }

    private fun readRow() {
        val row = pending.toString(Charsets.UTF_8.name()).trim()
        pending.reset()
        if (invalid || row.isEmpty()) return
        val match = numberedRow.matchEntire(row)
        val anchor = isAnchor(next)
        val text = if (anchor) match?.groupValues?.get(2)?.trim().orEmpty() else row
        if ((anchor && match?.groupValues?.get(1)?.toIntOrNull() != next + 1) || next >= sources.size ||
            text.isBlank() || !preservesNumbers(sources[next], text)
        ) {
            invalid = true
            return
        }
        emit(next++, text)
    }
}

internal data class ImageBatchResult(val fallbackBatches: Int, val fallbackRequests: Int, val limited: Boolean)

internal fun runImageBatches(
    plan: ImageBatchPlan,
    target: Language,
    checkCancelled: () -> Unit,
    translate: (ImagePrompt, (ByteArray) -> Unit) -> Boolean,
    publish: (Int, String) -> Unit,
): ImageBatchResult {
    val prefix = target.chineseName?.let { "将以下文本翻译为$it" } ?: "Translate to ${target.label}"
    val receipt = plan.amounts.size >= 2
    val delimited = if (target.chineseName != null) {
        (if (receipt) "（收据）" else "") + "，保留换行和编号，只输出翻译结果。"
    } else {
        (if (receipt) " (receipt)" else "") + ", preserving line breaks and numbers."
    }
    val isolated = if (target.chineseName != null) "只输出翻译结果，不要额外解释。"
        else "Output only the translation."
    val isolatedBody = if (target.chineseName != null) "。$isolated" else ". $isolated"
    val translated = mutableMapOf<ImageSegment, String>()
    fun complete(source: String, output: String) {
        plan.copies.getValue(source).forEach { segment ->
            translated[segment] = output
            val parts = (0 until plan.parts.getValue(segment.index))
                .mapNotNull { translated[ImageSegment(segment.index, it)] }
            if (parts.size == plan.parts.getValue(segment.index)) {
                publish(segment.index, parts.joinToString("\n") + plan.amounts[segment.index].orEmpty())
            }
        }
    }
    plan.untouched.forEach { (index, text) ->
        checkCancelled()
        publish(index, text)
    }
    var fallbackBatches = 0
    var fallbackRequests = 0
    var limited = false
    for (batch in plan.batches) {
        checkCancelled()
        if (batch.size > 1) {
            val input = batch.mapIndexed { index, text -> if (isAnchor(index)) "${index + 1}. $text" else text }
                .joinToString("\n")
            val cap = batch.sumOf { imageTokenCap(it) + 2 }.coerceAtMost(1024)
            val parser = ImageBatchReader(batch) { index, text -> complete(batch[index], text) }
            val hitLimit = translate(ImagePrompt(prefix, "$delimited\n\n$input", cap), parser::accept)
            if (parser.finish(hitLimit)) continue
            fallbackBatches++
            fallbackRequests += batch.size
        }
        for (source in batch) {
            checkCancelled()
            val bytes = ByteArrayOutputStream()
            val hitLimit = translate(ImagePrompt(prefix, "$isolatedBody\n\n$source", imageTokenCap(source))) { bytes.write(it) }
            limited = limited || hitLimit
            val output = bytes.toString(Charsets.UTF_8.name()).trim().replace(whitespace, " ")
            complete(source, output.takeIf { !hitLimit && it.isNotBlank() && preservesNumbers(source, it) } ?: source)
        }
    }
    return ImageBatchResult(fallbackBatches, fallbackRequests, limited)
}
