package io.github.nooobkevin.jpoffline

internal data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val bottom: Int,
    val region: ImageQuad? = null,
    val block: Int? = null,
    val sourceRows: Int = 1,
    val elements: List<OcrElement> = emptyList(),
)

internal data class OcrElement(val text: String, val bounds: ImageRect?)

private val extensionMisread = Regex("""(内線(?:番号)?[：:\s"'「“]*)[gｇ](?=[\s。．」"'”）)]|$)""")

internal fun correctOcrText(text: String): String =
    extensionMisread.replace(text) { it.groupValues[1] + "9" }
