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
private val numberedRow = Regex("""(\d{1,3})(?:[.、:．：][ \t]*|[ \t]+)(.+)""")
private val whitespace = Regex("\\s+")
private val spelledJapaneseNumber = Regex("[〇零一二三四五六七八九十百千万億兆]")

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

internal enum class ImagePromptMode { Numbered, Delimiters, Structured }

internal val defaultImagePromptMode = ImagePromptMode.Structured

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
    val originals = lines.mapIndexedNotNull { index, line ->
        line.text.trim().takeIf(String::isNotEmpty)?.let { index to it }
    }.toMap()
    val untouched = linkedMapOf<Int, String>()
    val parts = mutableMapOf<Int, Int>()
    val amounts = mutableMapOf<Int, String>()
    val copies = linkedMapOf<String, MutableList<ImageSegment>>()
    for (index in visibleFirst(lines, viewport)) {
        val text = originals[index] ?: continue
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
        if (batches.isEmpty() || bytes + size > 1_050 || batches.last().size >= 40) {
            batches.add(mutableListOf())
            bytes = 0
        }
        batches.last().add(chunk)
        bytes += size
    }
    return ImageBatchPlan(originals, untouched, parts, amounts, batches, copies)
}

internal class ImageBatchReader(
    private val sources: List<String>,
    private val separator: Char = '\n',
    private val retryNumericRow: ((Int) -> Unit)? = null,
    private val emit: (Int, String) -> Unit,
) {
    private val pending = ByteArrayOutputStream()
    private var next = 0
    private var invalid = false

    fun accept(bytes: ByteArray) {
        for (byte in bytes) {
            if (byte == separator.code.toByte()) readRow() else pending.write(byte.toInt())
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
        val text = match?.groupValues?.get(2)?.trim().orEmpty()
        if (match?.groupValues?.get(1)?.toIntOrNull() != next + 1 || next >= sources.size || text.isBlank()) {
            invalid = true
            return
        }
        if (!preservesNumbers(sources[next], text)) {
            if (retryNumericRow == null) invalid = true else retryNumericRow(next++)
            return
        }
        emit(next++, text)
    }
}

internal data class ImageBatchResult(
    val fallbackBatches: Int,
    val fallbackRequests: Int,
    val limited: Boolean,
    val keptOriginal: Int = 0,
)

internal fun ImageBatchPlan.neighbourContext(batch: List<String>): List<String> {
    val indexes = batch.flatMap { copies.getValue(it) }.map(ImageSegment::index).toSet()
    return indexes.flatMap { listOf(it - 1, it + 1) }.distinct().filterNot(indexes::contains)
        .sorted().mapNotNull { index ->
            originals[index]?.let { translationChunks(it, byteLimit = 72).firstOrNull() }
        }.distinct().take(3)
}

private fun batchPrompt(
    batch: List<String>,
    target: Language,
    glossary: List<GlossaryMatch>,
    neighbours: List<String>,
    receipt: Boolean,
    mode: ImagePromptMode,
): ImagePrompt {
    val zh = target.chineseName
    val separator = if (mode == ImagePromptMode.Delimiters) " | " else "\n"
    val input = batch.mapIndexed { index, text ->
        "${index + 1}. ${if (mode == ImagePromptMode.Delimiters) text.replace('|', '｜') else text}"
    }.joinToString(separator)
    val cap = batch.sumOf { imageTokenCap(it) + 4 }.coerceAtMost(1024)
    val terminology = terminologyBlock(glossary, target)
    val numbered = if (zh != null) "保留所有行号，逐行翻译，不要合并或添加行。" else
        "Keep all line numbers. Translate each line without adding or merging lines."
    val brand = if (zh != null) "未知的品牌名请保留原文。" else "Keep unknown brand names as written."
    val background = if (zh != null) {
        (if (receipt) listOf("收据。") else emptyList()) + neighbours
    } else {
        (if (receipt) listOf("Retail receipt.") else emptyList()) + neighbours
    }
    return when (mode) {
        ImagePromptMode.Numbered -> {
            val prefix = if (zh != null) "将以下文本翻译为$zh。" else "Translate the following text into ${target.label}."
            val context = if (zh != null) "相邻参考行（不要输出）：\n" else "Nearby reference lines (do not output):\n"
            val nearby = if (background.isEmpty()) "" else context + background.joinToString("\n", postfix = "\n")
            ImagePrompt(prefix, "\n$terminology$nearby$numbered $brand\n\n$input", cap)
        }
        ImagePromptMode.Delimiters -> {
            val prefix = if (zh != null) "请将以下文本准确翻译为$zh。" else
                "Please accurately translate the following text into ${target.label}."
            val keep = if (zh != null) "你必须在译文中保留等量的分隔符 |，绝对不可遗漏、转义或翻译该符号，并注意分隔符的位置。" else
                "Retain the exact same number of | delimiters. Do not omit, escape, or translate them; preserve their placements."
            val context = if (zh != null) "相邻参考行（不要输出）：\n" else "Nearby reference lines (do not output):\n"
            val nearby = if (background.isEmpty()) "" else context + background.joinToString("\n", postfix = "\n")
            ImagePrompt(prefix, "\n$terminology$nearby$keep\n$numbered $brand\n\n$input", cap)
        }
        ImagePromptMode.Structured -> {
            val prefix = if (zh != null) "【背景信息】\n" else "[Background Information]\n"
            val task = if (zh != null) "请结合背景信息将以下文本翻译为$zh。" else
                "Please translate the following text into ${target.label}, taking the provided background information into consideration."
            val source = if (zh != null) "【待翻译文本】" else "[Source Text]"
            val description = if (zh != null) "相邻编号行来自同一张图片。" else "Adjacent numbered lines come from the same image."
            ImagePrompt(prefix, (background + description).joinToString("\n", postfix = "\n") +
                "$terminology$task\n$numbered $brand\n$source\n$input", cap)
        }
    }
}

internal fun runImageBatches(
    plan: ImageBatchPlan,
    target: Language,
    checkCancelled: () -> Unit,
    translate: (ImagePrompt, (ByteArray) -> Unit) -> Boolean,
    mode: ImagePromptMode = defaultImagePromptMode,
    selectiveNumericRetry: Boolean = true,
    publish: (Int, String) -> Unit,
): ImageBatchResult {
    val receipt = plan.amounts.isNotEmpty() || plan.originals.values.any { it == "領収書" || it == "レシート" }
    val translated = mutableMapOf<ImageSegment, String>()
    fun complete(source: String, output: String) {
        val text = exactGlossaryTranslation(source, target, receipt) ?: output
        plan.copies.getValue(source).forEach { segment ->
            translated[segment] = text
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
    var keptOriginal = 0
    for (batch in plan.batches) {
        checkCancelled()
        val neighbours = plan.neighbourContext(batch)
        var retries = batch
        if (batch.size > 1 || neighbours.isNotEmpty()) {
            val separator = if (mode == ImagePromptMode.Delimiters) '|' else '\n'
            val mismatches = mutableListOf<Int>()
            val numericRetry: ((Int) -> Unit)? = if (selectiveNumericRetry) { index -> mismatches.add(index) } else null
            val parser = ImageBatchReader(batch, separator, numericRetry) { index, text -> complete(batch[index], text) }
            val prompt = batchPrompt(batch, target, glossaryMatches(batch, target), neighbours, receipt, mode)
            val hitLimit = translate(prompt, parser::accept)
            if (parser.finish(hitLimit)) {
                retries = mismatches.map(batch::get)
            } else {
                fallbackBatches++
            }
            fallbackRequests += retries.size
        }
        for (source in retries) {
            checkCancelled()
            val bytes = ByteArrayOutputStream()
            val template = TranslationRequest(source, target)
            val terminology = terminologyBlock(glossaryMatches(listOf(source), target), target)
            val prefix = if (terminology.isEmpty()) template.prompt("") else terminology.substringBefore('\n') + "\n"
            val body = if (terminology.isEmpty()) source else terminology.removePrefix(prefix) + template.prompt(source)
            val hitLimit = translate(ImagePrompt(prefix, body, imageTokenCap(source))) { bytes.write(it) }
            limited = limited || hitLimit
            val output = bytes.toString(Charsets.UTF_8.name()).trim()
            val usable = !hitLimit && output.isNotBlank() && '\n' !in output && preservesNumbers(source, output)
            if (!usable && exactGlossaryTranslation(source, target, receipt) == null) keptOriginal++
            complete(source, if (usable) output else source)
        }
    }
    return ImageBatchResult(fallbackBatches, fallbackRequests, limited, keptOriginal)
}
