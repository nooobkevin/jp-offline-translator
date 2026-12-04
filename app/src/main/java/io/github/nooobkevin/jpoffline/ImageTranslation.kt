package io.github.nooobkevin.jpoffline

import java.text.Normalizer

internal data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val bottom: Int,
    val region: ImageQuad? = null,
    val block: Int? = null,
    val sourceRows: Int = 1,
)

internal fun orderOcrLines(lines: List<OcrLine>): List<OcrLine> {
    val ordered = lines.filter { it.text.isNotBlank() }.sortedWith(compareBy(OcrLine::top, OcrLine::left))
    val rows = mutableListOf<MutableList<OcrLine>>()
    ordered.forEach { line ->
        val row = rows.lastOrNull()
        val anchor = row?.first()
        if (anchor != null && line.top < anchor.bottom &&
            (anchor.bottom - line.top) * 2 >= minOf(anchor.bottom - anchor.top, line.bottom - line.top)
        ) {
            row.add(line)
        } else {
            rows.add(mutableListOf(line))
        }
    }
    return rows.flatMap { it.sortedBy(OcrLine::left) }
}

internal data class ImageLineJob(
    val index: Int,
    val original: String,
    val prompts: List<String>,
    val chunks: List<String>,
    val isolatedPrompts: List<String>,
) {
    fun needsRetry(part: Int, output: String, hitLimit: Boolean = false): Boolean =
        prompts[part] != isolatedPrompts[part] &&
            (hitLimit || output.isBlank() || output.trim().lineSequence().drop(1).any { it.isNotBlank() } ||
                numberGroups(chunks[part]) != numberGroups(output))
}

private val nonLinguisticLine = Regex("[\\p{N}\\p{P}\\p{IsWhite_Space}]+")
private val digits = Regex("[0-9]+(?:,[0-9]{3})*")

internal fun numberGroups(text: String): List<String> =
    digits.findAll(Normalizer.normalize(text, Normalizer.Form.NFKC))
        .map { it.value.replace(",", "").trimStart('0') }.sorted().toList()

internal fun planImageTranslation(
    lines: List<OcrLine>,
    target: Language,
    withContext: Boolean = false,
): Sequence<ImageLineJob> =
    lines.asSequence().mapIndexedNotNull { index, line ->
        val text = line.text.trim()
        if (text.isEmpty()) return@mapIndexedNotNull null
        val request = TranslationRequest(text, target)
        val chunks = if (nonLinguisticLine.matches(text)) emptyList() else translationChunks(text)
        val isolated = chunks.map(request::prompt)
        val context = if (withContext && chunks.isNotEmpty()) nearbyText(lines, index) else ""
        val prefix = contextPrefix(context, target)
        ImageLineJob(index, text, isolated.map { prefix + it }, chunks, isolated)
    }

private fun nearbyText(lines: List<OcrLine>, index: Int): String =
    ((index - 1).coerceAtLeast(0)..(index + 1).coerceAtMost(lines.lastIndex))
        .filter { it != index }
        .mapNotNull { translationChunks(lines[it].text, byteLimit = 144).firstOrNull() }
        .joinToString("\n")

private fun contextPrefix(context: String, target: Language): String {
    if (context.isBlank()) return ""
    val instructions = if (target.chineseName != null) {
        "相邻行（仅供参考，不要翻译）："
    } else {
        "Adjacent lines (context only; do not translate):"
    }
    val focus = if (target.chineseName != null) "只翻译下方的目标行，保留数字和金额；名称不确定时保留原文。"
    else "Translate only the target line below. Preserve numbers and prices; keep names as written if unsure."
    return "$instructions\n$context\n\n$focus\n"
}
