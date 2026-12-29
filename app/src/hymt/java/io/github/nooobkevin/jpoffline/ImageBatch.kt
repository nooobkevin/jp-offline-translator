package io.github.nooobkevin.jpoffline

import java.io.ByteArrayOutputStream
import java.text.Normalizer

private val symbolsAndNumbers = Regex("""[\p{N}\p{P}\p{S}\p{IsWhite_Space}]+""")
private val latinOnly = Regex("""(?=.*\p{IsLatin})[\p{IsLatin}\p{M}\p{N}\p{P}\p{S}\p{IsWhite_Space}]+""")
private val identifier = Regex("""#?(?=[a-z0-9._/#-]*\d)[a-z0-9]+(?:[._/#-][a-z0-9]+)*""", RegexOption.IGNORE_CASE)
private val dateOrTime = Regex(
    """(?:(?:\d{2,4}年\s*)?\d{1,2}月\s*\d{1,2}日|\d{2,4}[-./]\d{1,2}[-./]\d{1,2})(?:[ T]\d{1,2}:\d{2}(?::\d{2})?)?""",
)
private val currencyWithUnit =
    Regex("""(?:JPY|USD|EUR)\s*[+\-−]?\d[\d,.]*|[+\-−]?\d[\d,.]*\s*(?:円|JPY|USD|EUR)""", RegexOption.IGNORE_CASE)
private val detachedAmount = Regex("""[\s　]+[+\-−]?(?:[￥¥$€£]\s*[0-9０-９][0-9０-９,.，．]*|[0-9０-９][0-9０-９,.，．]*円)$""")
private val numberedRow = Regex("""(\d{1,3})(?:[.、:．：][ \t]*|[ \t]+)(.+)""")
private val numberedRowPrefix = Regex("""\d{1,3}(?:[.、:．： \t].*)?""")
private val whitespace = Regex("\\s+")
private val spelledJapaneseNumber = Regex("[〇零一二三四五六七八九十百千万億兆]")

internal fun imageTrailingAmount(text: String): String? = detachedAmount.find(text)?.value

private fun preservesNumbers(source: String, output: String): Boolean {
    val expected = numberGroups(source)
    return expected == numberGroups(output) || (expected.isEmpty() && spelledJapaneseNumber.containsMatchIn(source))
}

internal fun skipImageLine(text: String): Boolean {
    val normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
    return normalized.isEmpty() || symbolsAndNumbers.matches(normalized) ||
        identifier.matches(normalized) || dateOrTime.matches(normalized) ||
        currencyWithUnit.matches(normalized) || latinOnly.matches(normalized)
}

internal fun imageTokenCap(text: String, target: Language = Language.English): Int {
    val length = text.codePointCount(0, text.length).coerceAtMost(252)
    return (8 + if (target.chineseName == null) 2 * length else (3 * length + 1) / 2).coerceAtLeast(16)
}

internal fun visibleFirst(lines: List<OcrLine>, viewport: ImageRect?): List<Int> =
    if (viewport == null) lines.indices.toList()
    else lines.indices.sortedBy { lines[it].region?.bounds?.intersect(viewport) == null }

internal data class ImagePrompt(val prefix: String, val body: String, val cap: Int)

internal fun imageLinePrefix(target: Language) = TranslationRequest("", target).prompt("")

internal fun <Item> imageLineGroups(
    items: List<Item>, width: Int = 8, copyPrefix: Boolean = false, prompt: (Item) -> ImagePrompt,
): List<List<Item>> {
    val result = mutableListOf<List<Item>>()
    var group = mutableListOf<Item>()
    var cost = 0
    for (item in items) {
        val request = prompt(item)
        val prefixCost = request.prefix.encodeToByteArray().size
        val bodyCost = request.body.encodeToByteArray().size + request.cap + 8
        val estimate = bodyCost + if (copyPrefix) 0 else prefixCost
        if (group.isNotEmpty() && (group.size == width || cost + estimate > 4096)) {
            result += group
            group = mutableListOf()
            cost = 0
        }
        if (group.isEmpty() && copyPrefix) cost += prefixCost
        group += item
        cost += estimate
    }
    if (group.isNotEmpty()) result += group
    return result
}

internal enum class ImagePromptMode { Numbered, Delimiters, Structured }

internal val defaultImagePromptMode = ImagePromptMode.Structured

internal data class ImageSegment(val index: Int, val part: Int)

internal data class ImageBatchPlan(
    val originals: Map<Int, String>,
    val untouched: Map<Int, String>,
    val parts: Map<Int, Int>,
    val amounts: Map<Int, String>,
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
        val amount = imageTrailingAmount(text)
        if (amount != null) amounts[index] = amount
        val chunks = translationChunks(text.removeSuffix(amount.orEmpty()))
            .map { it.replace(whitespace, " ") }
        parts[index] = chunks.size
        chunks.forEachIndexed { part, chunk -> copies.getOrPut(chunk, ::mutableListOf).add(ImageSegment(index, part)) }
    }
    return ImageBatchPlan(originals, untouched, parts, amounts, copies)
}

internal class ImageBatchReader(
    private val sources: List<String>,
    private val separator: Char = '\n',
    private val emit: (Int, String) -> Unit,
) {
    private val pending = ByteArrayOutputStream()
    private val seen = BooleanArray(sources.size)
    private val emitted = BooleanArray(sources.size)
    private val duplicated = BooleanArray(sources.size)
    private val validated = linkedMapOf<Int, String>()
    private var previous: Int? = null

    fun accept(bytes: ByteArray) {
        for (byte in bytes) {
            if (byte == '\n'.code.toByte() || byte == separator.code.toByte()) readRow() else pending.write(byte.toInt())
        }
    }

    fun finish(hitLimit: Boolean): List<Int> {
        if (hitLimit) {
            val tail = pending.toString(Charsets.UTF_8.name()).trim()
            if (tail.isNotEmpty() && !numberedRowPrefix.matches(tail)) invalidatePrevious()
        } else {
            readRow()
        }
        for ((idx, text) in validated) {
            if (!emitted[idx] && !duplicated[idx]) {
                emitted[idx] = true
                emit(idx, text)
            }
        }
        return sources.indices.filter { it !in validated || duplicated[it] }
    }

    private fun readRow() {
        val row = pending.toString(Charsets.UTF_8.name()).trim()
        pending.reset()
        if (row.isEmpty()) return
        val match = numberedRow.matchEntire(row)
        val text = match?.groupValues?.get(2)?.trim().orEmpty()
        val index = match?.groupValues?.get(1)?.toIntOrNull()?.minus(1)
        if (index == null) {
            invalidatePrevious()
            return
        }
        if (index !in sources.indices) {
            flushPrevious()
            previous = null
            return
        }
        flushPrevious()
        previous = index
        if (!seen[index] && text.isNotBlank() && preservesNumbers(sources[index], text)) {
            validated[index] = text
        } else {
            if (seen[index]) duplicated[index] = true
            validated.remove(index)
        }
        seen[index] = true
    }

    private fun flushPrevious() {
        val prev = previous ?: return
        if (prev in sources.indices && !emitted[prev] && !duplicated[prev]) {
            val text = validated[prev] ?: return
            emitted[prev] = true
            emit(prev, text)
        }
    }

    private fun invalidatePrevious() {
        previous?.let { validated.remove(it) }
        previous = null
    }
}

internal data class ImageBatchResult(
    val initialRequests: Int,
    val fallbackRequests: Int,
    val fallbackRows: Int,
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
    retry: Boolean,
): ImagePrompt {
    val zh = target.chineseName
    val separator = if (mode == ImagePromptMode.Delimiters) " | " else "\n"
    val input = batch.mapIndexed { index, text ->
        "${index + 1}. ${if (mode == ImagePromptMode.Delimiters) text.replace('|', '｜') else text}"
    }.joinToString(separator)
    val cap = batch.sumOf { imageTokenCap(it, target) + 4 }.coerceAtMost(2048)
    val terminology = terminologyBlock(glossary, target)
    val numbered = if (zh != null) "保留所有行号，逐行翻译，不要合并或添加行。" else
        "Keep all line numbers. Translate each line without adding or merging lines."
    val brand = if (zh != null) "未知的品牌名请保留原文。" else "Keep unknown brand names as written."
    val preserveDelimiter = if (mode != ImagePromptMode.Delimiters) "" else if (zh != null) {
        "每行之间的分隔符 | 必须原样保留。\n"
    } else "Preserve every | separator between the numbered rows.\n"
    if (glossary.any(GlossaryMatch::required)) {
        val prefix = terminology.substringBefore('\n') + "\n"
        val request = TranslationRequest(input, target)
        return ImagePrompt(prefix,
            terminology.removePrefix(prefix) + "$numbered $brand\n$preserveDelimiter" + request.prompt(input), cap)
    }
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
        ImagePromptMode.Delimiters, ImagePromptMode.Structured -> {
            val header = if (zh != null) "【背景信息】\n" else "[Background Information]\n"
            val task = if (zh != null) "请结合背景信息将以下文本翻译为$zh。" else
                "Please translate the following text into ${target.label}, taking the provided background information into consideration."
            val source = if (zh != null) "【待翻译文本】" else "[Source Text]"
            val description = if (zh != null) "相邻编号行来自同一张图片。" else "Adjacent numbered lines come from the same image."
            val prefix = "$header$description\n$numbered $brand\n$preserveDelimiter"
            val retryGuidance = if (!retry) "" else if (zh != null) {
                "只翻译下面列出的行，保留原有数字，不要补全残缺内容。\n"
            } else "Translate only the listed rows. Keep the original digits and do not fill in missing text.\n"
            val contextLines = if (background.isEmpty()) "" else background.joinToString("\n", postfix = "\n")
            ImagePrompt(prefix, "$contextLines$retryGuidance$terminology\n$task\n\n$source\n$input", cap)
        }
    }
}

internal fun runImageBatches(
    plan: ImageBatchPlan,
    target: Language,
    checkCancelled: () -> Unit,
    translate: (ImagePrompt, (ByteArray) -> Unit) -> Boolean,
    mode: ImagePromptMode = defaultImagePromptMode,
    fits: (ImagePrompt) -> Boolean = { true },
    customTerms: List<GlossaryMatch> = emptyList(),
    independent: ((List<ImagePrompt>, (Int, String, Boolean) -> Unit) -> Unit)? = null,
    independentWidth: Int = 8,
    independentCopyPrefix: Boolean = false,
    publish: (Int, String) -> Unit,
): ImageBatchResult {
    val receipt = plan.amounts.isNotEmpty() || plan.originals.values.any { it == "領収書" || it == "レシート" }
    val glossary = pageGlossary(plan.parts.keys.map(plan.originals::getValue), target, customTerms)
    fun matches(rows: List<String>) = glossary.filter { term -> rows.any { term.source in it } }
    fun exact(source: String) = glossary.firstOrNull { it.required && it.source == source }?.translation
        ?: exactGlossaryTranslation(source, target, receipt)
    val replacements = glossary.filter { it.required && it.source != it.translation }
        .associate { it.source to it.translation }
    val termPattern = replacements.keys.takeIf { it.isNotEmpty() }?.let { keys ->
        Regex(keys.sortedByDescending(String::length).joinToString("|", transform = Regex::escape))
    }
    fun applyTerms(source: String, output: String): String = termPattern?.replace(output) { match ->
        val translation = replacements.getValue(match.value)
        if (match.value !in source || translation in output) match.value else translation
    } ?: output
    fun validTerms(source: String, output: String) = matches(listOf(source)).none {
        it.required && !output.contains(it.translation, ignoreCase = true)
    }
    val translated = mutableMapOf<ImageSegment, String>()
    fun complete(source: String, output: String) {
        val text = exact(source) ?: applyTerms(source, output)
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
    var initialRequests = 0
    var fallbackRequests = 0
    var limited = false
    var keptOriginal = 0

    fun keep(source: String) {
        if (exact(source) == null) keptOriginal++
        complete(source, source)
    }

    if (independent != null) {
        val prefix = imageLinePrefix(target)
        val requests = plan.copies.keys.map { source ->
            source to ImagePrompt(prefix, terminologyBlock(matches(listOf(source)), target) + source, imageTokenCap(source, target))
        }
        for (group in imageLineGroups(requests, independentWidth, independentCopyPrefix) { it.second }) {
            checkCancelled()
            initialRequests++
            independent(group.map { it.second }) { index, text, hitLimit ->
                val source = group[index].first
                val output = text.trim()
                limited = limited || hitLimit
                if (!hitLimit && output.isNotBlank() && '\n' !in output && preservesNumbers(source, output) &&
                    validTerms(source, applyTerms(source, output))) {
                    complete(source, output)
                } else {
                    keep(source)
                }
            }
        }
        return ImageBatchResult(initialRequests, 0, 0, limited, keptOriginal)
    }

    fun retryOne(source: String) {
        checkCancelled()
        val bytes = ByteArrayOutputStream()
        val template = TranslationRequest(source, target)
        val terminology = terminologyBlock(matches(listOf(source)), target)
        val prefix = if (terminology.isEmpty()) template.prompt("") else terminology.substringBefore('\n') + "\n"
        val body = if (terminology.isEmpty()) source else terminology.removePrefix(prefix) + template.prompt(source)
        fallbackRequests++
        val hitLimit = translate(ImagePrompt(prefix, body, imageTokenCap(source, target))) { bytes.write(it) }
        limited = limited || hitLimit
        val output = bytes.toString(Charsets.UTF_8.name()).trim()
        if (!hitLimit && output.isNotBlank() && '\n' !in output && preservesNumbers(source, output) &&
            validTerms(source, applyTerms(source, output))) {
            complete(source, output)
        } else {
            keep(source)
        }
    }

    fun partitions(rows: List<String>, format: ImagePromptMode, includeNeighbours: Boolean) = sequence {
        var start = 0
        while (start < rows.size) {
            checkCancelled()
            val maximum = (rows.size - start).coerceAtMost(999)
            fun prompt(size: Int): ImagePrompt {
                val batch = rows.subList(start, start + size)
                val neighbours = if (includeNeighbours) plan.neighbourContext(batch) else emptyList()
                return batchPrompt(batch, target, matches(batch), neighbours, receipt, format,
                    retry = !includeNeighbours)
            }
            var size = maximum
            var request = prompt(size)
            if (!fits(request)) {
                var low = 1
                var high = maximum - 1
                size = 0
                while (low <= high) {
                    val middle = (low + high) / 2
                    val candidate = prompt(middle)
                    if (fits(candidate)) {
                        size = middle
                        request = candidate
                        low = middle + 1
                    } else high = middle - 1
                }
                check(size > 0) { "A photo row exceeds the translation context." }
            }
            yield(rows.subList(start, start + size) to request)
            start += size
        }
    }

    fun infer(rows: List<String>, format: ImagePromptMode, prompt: ImagePrompt): List<String> {
        val separator = if (format == ImagePromptMode.Delimiters) '|' else '\n'
        val missingTerms = mutableListOf<Int>()
        val parser = ImageBatchReader(rows, separator) { index, text ->
            val source = rows[index]
            if (exact(source) != null || validTerms(source, applyTerms(source, text))) complete(source, text)
            else missingTerms += index
        }
        val hitLimit = translate(prompt, parser::accept)
        limited = limited || hitLimit
        return (parser.finish(hitLimit) + missingTerms).sorted().map(rows::get)
    }

    val unresolved = mutableListOf<String>()
    for ((rows, prompt) in partitions(plan.copies.keys.toList(), mode, includeNeighbours = true)) {
        initialRequests++
        unresolved += infer(rows, mode, prompt)
    }
    val retries = unresolved.filter { source ->
        val known = exact(source)
        if (known != null) complete(source, known)
        known == null
    }
    if (retries.size == 1) {
        retryOne(retries.single())
    } else {
        val retryMode = ImagePromptMode.Structured
        for ((rows, prompt) in partitions(retries, retryMode, includeNeighbours = false)) {
            fallbackRequests++
            infer(rows, retryMode, prompt).forEach(::keep)
        }
    }
    return ImageBatchResult(initialRequests, fallbackRequests, unresolved.size, limited, keptOriginal)
}
