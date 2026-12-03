package io.github.nooobkevin.jpoffline

internal data class OcrBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val bottom: Int,
    val region: ImageQuad? = null,
)

internal fun orderOcrBlocks(blocks: List<OcrBlock>): List<OcrBlock> {
    val ordered = blocks.filter { it.text.isNotBlank() }.sortedWith(compareBy(OcrBlock::top, OcrBlock::left))
    val rows = mutableListOf<MutableList<OcrBlock>>()
    ordered.forEach { block ->
        val row = rows.lastOrNull()
        val anchor = row?.first()
        if (anchor != null && block.top < anchor.bottom &&
            (anchor.bottom - block.top) * 2 >= minOf(anchor.bottom - anchor.top, block.bottom - block.top)
        ) {
            row.add(block)
        } else {
            rows.add(mutableListOf(block))
        }
    }
    return rows.flatMap { it.sortedBy(OcrBlock::left) }
}

internal data class ImageBlockJob(val index: Int, val original: String, val prompts: List<String>)

private val nonLinguisticBlock = Regex("[\\p{N}\\p{P}\\p{IsWhite_Space}]+")

internal fun planImageTranslation(blocks: List<OcrBlock>, target: Language): Sequence<ImageBlockJob> =
    blocks.asSequence().mapIndexedNotNull { index, block ->
        val text = block.text.trim()
        if (text.isEmpty()) return@mapIndexedNotNull null
        val request = TranslationRequest(text, target)
        val prompts = if (nonLinguisticBlock.matches(text)) emptyList()
        else translationChunks(text).map(request::prompt)
        ImageBlockJob(index, text, prompts)
    }
