package io.github.nooobkevin.jpoffline

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal const val DefaultHyMtModelName = "Hy-MT3-1.8B-Q4_K_M.gguf"

internal data class HyMtPrompt(val prefix: String, val body: String, val cap: Int)

internal data class HyMtBatchItem(val index: Int, val source: String)

internal object HyMtModelStore {
    private val ggufMagic = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    fun locate(context: Context): File? {
        val dirs = listOfNotNull(context.filesDir, context.getExternalFilesDir(null))
        for (dir in dirs) {
            val preferred = File(dir, DefaultHyMtModelName)
            if (preferred.isFile && preferred.length() > 1_048_576L) return preferred
        }
        for (dir in dirs) {
            val fallback = dir.listFiles()?.firstOrNull {
                it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 1_048_576L
            }
            if (fallback != null) return fallback
        }
        return null
    }

    fun cacheDirectory(context: Context): File = File(context.cacheDir, "hymt-cache").apply { mkdirs() }

    fun importFromUri(context: Context, uri: Uri): File {
        val resolver = context.contentResolver
        val header = ByteArray(4)
        val read = resolver.openInputStream(uri)?.use { it.read(header) } ?: -1
        require(read == 4 && header.contentEquals(ggufMagic)) { "Selected file is not a valid GGUF model." }
        val target = File(context.filesDir, DefaultHyMtModelName)
        val temp = File(context.filesDir, "$DefaultHyMtModelName.tmp")
        try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                    output.fd.sync()
                }
            } ?: error("Could not open selected file.")
            if (target.exists() && !target.delete()) error("Could not replace existing model file.")
            if (!temp.renameTo(target)) error("Could not save imported model file.")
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
    val chinese = target == LiteTarget.Chinese
    val prefix = if (chinese) {
        "【背景信息】\n相邻编号行来自同一张图片。\n保留所有行号，逐行翻译，不要合并或添加行。 未知的品牌名请保留原文。\n"
    } else {
        "[Background Information]\nAdjacent numbered lines come from the same image.\nKeep all line numbers. Translate each line without adding or merging lines. Keep unknown brand names as written.\n"
    }
    val task = if (chinese) {
        "请结合背景信息将以下文本翻译为简体中文。"
    } else {
        "Please translate the following text into English, taking the provided background information into consideration."
    }
    val header = if (chinese) "【待翻译文本】" else "[Source Text]"
    val numbered = sources.mapIndexed { i, text -> "${i + 1}. ${text.replace('\n', ' ').trim()}" }.joinToString("\n")
    val body = "\n$task\n\n$header\n$numbered"
    val cap = sources.sumOf { estimateRefineCap(it, chinese) + 6 }.coerceIn(64, 1024)
    return HyMtPrompt(prefix, body, cap)
}

internal fun buildPlainTextRefinePrompt(text: String, target: LiteTarget): HyMtPrompt {
    val chinese = target == LiteTarget.Chinese
    val prefix = if (chinese) {
        "将以下文本翻译为简体中文，注意只需要输出翻译后的结果，不要额外解释："
    } else {
        "Translate the following segment into English, without additional explanation."
    }
    val body = "\n\n${text.trim()}"
    val cap = estimateRefineCap(text, chinese).coerceIn(64, 1024)
    return HyMtPrompt(prefix, body, cap)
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
private val digitTokenRegex = Regex("""\d+""")

internal fun digitsCompatible(source: String, translated: String): Boolean {
    val sourceDigits = digitTokenRegex.findAll(source).map { it.value }.toList()
    if (sourceDigits.isEmpty()) return true
    val translatedDigits = digitTokenRegex.findAll(translated).map { it.value }.toSet()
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
