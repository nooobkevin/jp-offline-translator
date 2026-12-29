package io.github.nooobkevin.jpoffline

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale

internal const val DefaultHyMtModelName = "Hy-MT3-1.8B-Q4_K_M.gguf"

internal data class HyMtPrompt(val prefix: String, val body: String, val cap: Int)

internal data class HyMtBatchItem(val index: Int, val source: String)

internal data class HyMtRefinePlan(
    val paragraphs: List<String>,
    val items: List<HyMtBatchItem>,
    val paragraphToRequest: List<Int?>,
    val protectedUrls: List<List<String>> = List(paragraphs.size) { emptyList() },
) {
    fun restore(
        refinedByRequest: List<String?>,
        draftParagraphs: List<String>,
        draftHasTranslation: List<Boolean>,
    ): Pair<List<String>, List<Boolean>> {
        val output = ArrayList<String>(paragraphs.size)
        val translatedFlags = ArrayList<Boolean>(paragraphs.size)
        for (index in paragraphs.indices) {
            val reqIndex = paragraphToRequest[index]
            if (reqIndex != null) {
                val refined = refinedByRequest.getOrNull(reqIndex)?.trim()?.takeIf(String::isNotEmpty)
                if (refined != null) {
                    output.add(refined)
                    translatedFlags.add(true)
                } else {
                    val draft = draftParagraphs.getOrNull(index)
                    if (!draft.isNullOrBlank()) {
                        output.add(draft)
                        translatedFlags.add(draftHasTranslation.getOrElse(index) { true })
                    } else {
                        output.add(paragraphs[index])
                        translatedFlags.add(false)
                    }
                }
            } else {
                output.add(paragraphs[index])
                translatedFlags.add(false)
            }
        }
        return output to translatedFlags
    }
}

private val urlTokenRegex = Regex("""(?i)(?:https?://|www\.)[A-Z0-9._~:/?#\[\]@!${'$'}&'()*+,;=%-]*[A-Z0-9_~/#@%+=-]""")

internal fun buildHyMtRefinePlan(paragraphs: List<OcrParagraph>): HyMtRefinePlan {
    val texts = paragraphs.map { it.source.text }
    val urls = texts.map { text -> urlTokenRegex.findAll(text).map { it.value }.toList() }
    val dedup = LinkedHashMap<String, Int>()
    val items = mutableListOf<HyMtBatchItem>()
    val mapping = ArrayList<Int?>(paragraphs.size)
    for (paragraph in paragraphs) {
        val raw = paragraph.source.text
        val script = raw.rowScript()
        if (script != RowScript.Japanese && script != RowScript.Mixed) {
            mapping.add(null)
            continue
        }
        val normalized = normalizeJapaneseOcr(paragraph.source.mtSubstring()).trim()
        if (normalized.isEmpty() || normalized.none(Char::isJapaneseScript)) {
            mapping.add(null)
            continue
        }
        val reqIndex = dedup.getOrPut(normalized) {
            val next = items.size
            items.add(HyMtBatchItem(next, normalized))
            next
        }
        mapping.add(reqIndex)
    }
    return HyMtRefinePlan(texts, items, mapping, urls)
}

internal object HyMtModelStore {
    private val ggufMagic = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    fun locate(context: Context): File? {
        val dirs = listOfNotNull(context.filesDir, context.getExternalFilesDir(null))
        for (dir in dirs) {
            val preferred = File(dir, DefaultHyMtModelName)
            if (preferred.isFile && preferred.length() > 1_048_576L) return preferred
            val fallback = dir.listFiles()?.filter {
                it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 1_048_576L
            }?.maxByOrNull(File::lastModified)
            if (fallback != null) return fallback
        }
        return null
    }

    fun cacheDirectory(context: Context): File = File(context.cacheDir, "hymt-cache").apply { mkdirs() }

    private fun resolveImportName(context: Context, uri: Uri): Pair<String, Long> {
        var displayName: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) displayName = cursor.getString(nameIdx)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
        }
        val cleaned = displayName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.endsWith(".gguf", ignoreCase = true) && !it.contains("..") }
            ?: DefaultHyMtModelName
        return cleaned to size
    }

    fun importFromUri(
        context: Context,
        uri: Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): File {
        val resolver = context.contentResolver
        val header = ByteArray(4)
        val read = resolver.openInputStream(uri)?.use { it.read(header) } ?: -1
        require(read == 4 && header.contentEquals(ggufMagic)) { "Selected file is not a valid GGUF model." }
        val (targetName, totalBytes) = resolveImportName(context, uri)
        val target = File(context.filesDir, targetName)
        val temp = File(context.filesDir, "$targetName.tmp")
        try {
            var copied = 0L
            var lastReported = 0L
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        if (isCancelled()) throw CancellationException("匯入已取消")
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        if (copied - lastReported >= 4L * 1024 * 1024 || (totalBytes > 0 && copied >= totalBytes)) {
                            lastReported = copied
                            onProgress(copied, totalBytes)
                        }
                    }
                    output.fd.sync()
                }
            } ?: error("Could not open selected file.")
            if (isCancelled()) throw CancellationException("匯入已取消")
            if (target.exists() && !target.delete()) error("Could not replace existing model file.")
            if (!temp.renameTo(target)) error("Could not save imported model file.")
            context.filesDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".gguf", ignoreCase = true) && file.canonicalPath != target.canonicalPath) {
                    file.delete()
                }
            }
            cacheDirectory(context).listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
            onProgress(copied, if (totalBytes > 0) totalBytes else copied)
            return target
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    fun formatSize(bytes: Long): String {
        val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gib >= 1.0) String.format(Locale.US, "%.2f GB", gib)
        else String.format(Locale.US, "%.0f MB", bytes.toDouble() / (1024.0 * 1024.0))
    }
}

internal fun buildRefineBatchPrompt(sources: List<String>, target: LiteTarget): HyMtPrompt {
    val chineseName = when (target) {
        LiteTarget.Chinese -> "简体中文"
        LiteTarget.TraditionalChinese -> "繁体中文"
        LiteTarget.English -> null
    }
    val chinese = chineseName != null
    val prefix = if (chinese) {
        "【背景信息】\n相邻编号行来自同一张图片。\n保留所有行号，逐行翻译，不要合并或添加行。 未知的品牌名请保留原文。\n"
    } else {
        "[Background Information]\nAdjacent numbered lines come from the same image.\nKeep all line numbers. Translate each line without adding or merging lines. Keep unknown brand names as written.\n"
    }
    val task = if (chinese) {
        "请结合背景信息将以下文本翻译为$chineseName。"
    } else {
        "Please translate the following text into English, taking the provided background information into consideration."
    }
    val header = if (chinese) "【待翻译文本】" else "[Source Text]"
    val numbered = sources.mapIndexed { i, text -> "${i + 1}. ${text.replace('\n', ' ').trim()}" }.joinToString("\n")
    val body = "\n$task\n\n$header\n$numbered"
    val cap = sources.sumOf { estimateRefineCap(it, chinese) + 6 }.coerceIn(64, 1024)
    return HyMtPrompt(prefix, body, cap)
}

internal fun buildSingleRefinePrompt(source: String, target: LiteTarget): HyMtPrompt {
    val cleaned = source.replace('\n', ' ').trim()
    return buildPlainTextRefinePrompt(cleaned, target)
}

internal fun buildPlainTextRefinePrompt(text: String, target: LiteTarget): HyMtPrompt {
    val chineseName = when (target) {
        LiteTarget.Chinese -> "简体中文"
        LiteTarget.TraditionalChinese -> "繁体中文"
        LiteTarget.English -> null
    }
    val chinese = chineseName != null
    val prefix = if (chinese) {
        "将以下文本翻译为$chineseName，注意只需要输出翻译后的结果，不要额外解释："
    } else {
        "Translate the following text into English. Note that you should only output the translated result without any additional explanation:"
    }
    val body = "\n\n${text.trim()}"
    val cap = estimateRefineCap(text, chinese).coerceIn(64, 1024)
    return HyMtPrompt(prefix, body, cap)
}

internal fun textHasCjk(text: String): Boolean = text.any { ch ->
    ch in '\u3400'..'\u4dbf' || ch in '\u4e00'..'\u9fff' || ch in '\uf900'..'\ufaff'
}

internal fun buildReverseJapanesePrompt(text: String, polite: Boolean = true): HyMtPrompt {
    val trimmed = text.trim()
    val cjk = textHasCjk(trimmed)
    val prefix = when {
        cjk && polite -> "请将以下文本翻译为日语。\n注意翻译的风格要严格符合【礼貌】"
        cjk -> "将以下文本翻译为日语，注意只需要输出翻译后的结果，不要额外解释："
        polite -> "Please translate the following text into Japanese. Note that the translation style must strictly conform to [polite]:"
        else -> "Translate the following text into Japanese. Note that you should only output the translated result without any additional explanation:"
    }
    val body = "\n\n$trimmed"
    val cap = (trimmed.length * 3 + 48).coerceIn(64, 1024)
    return HyMtPrompt(prefix, body, cap)
}

private val sentenceBoundaryCodes = "。！？.!?；;".map(Char::code).toSet()
private val blankLineRegex = Regex("""(?:\r?\n[ \t]*){2,}""")

internal fun splitPlainTextChunks(text: String, byteLimit: Int = 700): List<String> {
    require(byteLimit >= 4)
    return buildList {
        blankLineRegex.split(text).forEach { paragraph ->
            val trimmedParagraph = paragraph.trim()
            if (trimmedParagraph.isEmpty()) return@forEach
            var start = 0
            while (start < trimmedParagraph.length) {
                var end = start
                var boundary = start
                var bytes = 0
                while (end < trimmedParagraph.length) {
                    val codePoint = trimmedParagraph.codePointAt(end)
                    val width = when {
                        codePoint <= 0x7f -> 1
                        codePoint <= 0x7ff -> 2
                        codePoint <= 0xffff -> 3
                        else -> 4
                    }
                    if (bytes + width > byteLimit) break
                    bytes += width
                    end += Character.charCount(codePoint)
                    if (Character.isWhitespace(codePoint) || codePoint in sentenceBoundaryCodes) boundary = end
                }
                if (end < trimmedParagraph.length && boundary > start) end = boundary
                trimmedParagraph.substring(start, end).trim().takeIf(String::isNotEmpty)?.let(::add)
                start = end
            }
        }
    }
}

internal fun estimateRefineCap(source: String, chinese: Boolean): Int {
    val length = source.trim().length.coerceAtLeast(1)
    return if (chinese) (length * 2 + 24).coerceAtMost(512) else (length * 3 + 32).coerceAtMost(512)
}

internal fun chunkRefineItems(items: List<HyMtBatchItem>, maxChars: Int = 420, maxItems: Int = 8): List<List<HyMtBatchItem>> {
    if (items.isEmpty()) return emptyList()
    val batches = mutableListOf<List<HyMtBatchItem>>()
    var current = mutableListOf<HyMtBatchItem>()
    var chars = 0
    for (item in items) {
        val len = item.source.length + 6
        if (current.isNotEmpty() && (current.size >= maxItems || chars + len > maxChars)) {
            batches.add(current)
            current = mutableListOf()
            chars = 0
        }
        current.add(item)
        chars += len
    }
    if (current.isNotEmpty()) batches.add(current)
    return batches
}

private val numberedRowRegex = Regex("""^\s*(\d+)\s*[.。、:：)\]]\s*(.*)$""")
private val digitTokenRegex = Regex("""\d+(?:,\d{3})*""")

internal fun digitsCompatible(source: String, translated: String): Boolean {
    val normSource = Normalizer.normalize(source, Normalizer.Form.NFKC)
    val normTranslated = Normalizer.normalize(translated, Normalizer.Form.NFKC)
    val sourceDigits = digitTokenRegex.findAll(normSource).map { it.value.replace(",", "") }.toList()
    if (sourceDigits.isEmpty()) return true
    val translatedDigits = digitTokenRegex.findAll(normTranslated).map { it.value.replace(",", "") }.toSet()
    return sourceDigits.all { it in translatedDigits }
}

internal class StreamingRowParser(
    private val sources: List<String>,
    private val onRow: (localIndex: Int, text: String) -> Unit,
) {
    private val pendingBytes = ByteArrayOutputStream()
    private val lineBuffer = StringBuilder()
    private val rows = arrayOfNulls<String>(sources.size)
    private val accepted = arrayOfNulls<String>(sources.size)
    private var activeRow = -1

    fun append(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        pendingBytes.write(bytes)
        val decoded = decodeCompleteUtf8(pendingBytes)
        if (decoded.isEmpty()) return
        for (ch in decoded) {
            if (ch == '\n') {
                processLine(lineBuffer.toString())
                lineBuffer.setLength(0)
            } else if (ch != '\r') {
                lineBuffer.append(ch)
            }
        }
    }

    fun finish(acceptTail: Boolean = true): List<String?> {
        if (!acceptTail) return accepted.toList()
        val tail = pendingBytes.toByteArray()
        pendingBytes.reset()
        if (tail.isNotEmpty()) lineBuffer.append(tail.decodeToString())
        if (lineBuffer.isNotEmpty()) {
            processLine(lineBuffer.toString())
            lineBuffer.setLength(0)
        }
        flushActive()
        return accepted.toList()
    }

    private fun processLine(rawLine: String) {
        val line = rawLine.trim()
        if (line.isEmpty()) return
        val match = numberedRowRegex.matchEntire(line)
        if (match != null) {
            val number = match.groupValues[1].toIntOrNull()
            if (number != null && number in 1..sources.size) {
                flushActive()
                val idx = number - 1
                activeRow = idx
                val content = match.groupValues[2].trim()
                rows[idx] = if (rows[idx].isNullOrEmpty()) content else "${rows[idx]} $content".trim()
                return
            }
        }
        if (activeRow in rows.indices) {
            rows[activeRow] = if (rows[activeRow].isNullOrEmpty()) line else "${rows[activeRow]} $line".trim()
        } else if (sources.size == 1 && rows[0] == null) {
            activeRow = 0
            rows[0] = line
        }
    }

    private fun flushActive() {
        val idx = activeRow
        if (idx !in rows.indices || accepted[idx] != null) return
        val text = rows[idx]?.trim().orEmpty()
        if (text.isNotEmpty() && digitsCompatible(sources[idx], text)) {
            accepted[idx] = text
            onRow(idx, text)
        }
    }
}

internal fun decodeCompleteUtf8(buffer: ByteArrayOutputStream): String {
    val raw = buffer.toByteArray()
    if (raw.isEmpty()) return ""
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val input = ByteBuffer.wrap(raw)
    val output = CharBuffer.allocate(raw.size)
    val result = decoder.decode(input, output, false)
    val consumed = input.position()
    if (consumed == 0 && !result.isMalformed) return ""
    buffer.reset()
    if (result.isMalformed) {
        val bad = raw.decodeToString()
        return bad
    }
    if (consumed < raw.size) {
        buffer.write(raw, consumed, raw.size - consumed)
    }
    output.flip()
    return output.toString()
}
