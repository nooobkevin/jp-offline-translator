package io.github.nooobkevin.jpoffline

internal data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val bottom: Int,
    val region: ImageQuad? = null,
    val block: Int? = null,
    val sourceRows: Int = 1,
)
