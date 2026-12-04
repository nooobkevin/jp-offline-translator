package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.text.LineBreaker
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.roundToInt

private val whitespace = Regex("""\s+""")

internal fun prepareParagraphOverlay(label: OverlayLabel, placement: OverlayPlacement? = null): PreparedOverlay {
    val size = placement?.size ?: label.box.bounds.size
    val width = (size.width * .92f).toInt().coerceAtLeast(1)
    val height = size.height
    val text = label.text.trim().replace(whitespace, " ")
    fun layout(fontSize: Float): StaticLayout {
        val ink = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = contrastInk(label.background)
            textSize = fontSize
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, ink, width)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE).setIncludePad(false).build()
    }
    fun StaticLayout.fits() = this.height <= size.height * .92f &&
        (0 until lineCount).all { getLineWidth(it) <= width }
    var lower = .25f
    var upper = (height * .78f).coerceAtLeast(lower)
    var fit = layout(upper)
    if (!fit.fits()) {
        fit = layout(lower)
        repeat(7) {
            val fontSize = (lower + upper) / 2f
            val candidate = layout(fontSize)
            if (candidate.fits()) {
                lower = fontSize
                fit = candidate
            } else upper = fontSize
        }
    }
    return PreparedOverlay(label, text, fit.paint, 0f, fit, placement)
}

internal fun sampleQuadBackground(
    quad: ImageQuad,
    width: Int,
    height: Int,
    pixel: (Int, Int) -> Int,
): Int {
    val points = quad.points
    val size = quad.layoutSize
    val distance = (minOf(size.width, size.height) * .12f).coerceIn(1.5f, 6f)
    val samples = IntArray(128)
    var count = 0
    for (edge in points.indices) {
        val start = points[edge]
        val end = points[(edge + 1) % points.size]
        val length = start.distanceTo(end)
        if (length <= 0f) continue
        val dx = end.x - start.x
        val dy = end.y - start.y
        for (ring in 1..2) for (step in 0 until 16) {
            val fraction = (step + .5f) / 16
            val offset = distance * ring / length
            val column = (start.x + dx * fraction + dy * offset).roundToInt()
            val row = (start.y + dy * fraction - dx * offset).roundToInt()
            if (column in 0 until width && row in 0 until height) samples[count++] = pixel(column, row)
        }
    }
    if (count == 0) return sampleLineBackground(quad.bounds, width, height, pixel)
    fun median(shift: Int) = IntArray(count) { samples[it] ushr shift and 0xff }.apply { sort() }[count / 2] shl shift
    return 0xff000000.toInt() or median(16) or median(8) or median(0)
}

internal fun prepareFrozenOverlay(bitmap: Bitmap, index: Int, quad: ImageQuad, text: String): PreparedOverlay? {
    val box = quad.bounds.intersect(ImageRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()))
        ?.let { OverlayLineBox(index, it) } ?: return null
    val size = quad.layoutSize
    if (minOf(size.width, size.height) < 1f) return null
    val corners = quad.points
    val vertical = size.height >= size.width * 1.55f
    val destination = if (vertical) corners.drop(1) + corners.take(1) else corners
    val layoutSize = if (vertical) ImageSize(size.height, size.width) else size
    val transform = Matrix()
    val source = ImageRect(0f, 0f, layoutSize.width, layoutSize.height).quad().points
    if (!transform.setPolyToPoly(source.toCoordinates(), 0, destination.toCoordinates(), 0, 4)) return null
    val clip = Path().apply {
        moveTo(corners.first().x, corners.first().y)
        corners.drop(1).forEach { lineTo(it.x, it.y) }
        close()
    }
    val color = sampleQuadBackground(quad, bitmap.width, bitmap.height, bitmap::getPixel)
    return prepareParagraphOverlay(OverlayLabel(box, text, color), OverlayPlacement(clip, transform, layoutSize))
}

internal fun prepareFrozenRows(image: OcrImage, rows: List<TranslatedRow>): List<PreparedOverlay> =
    rows.mapNotNull { (index, text) ->
        image.lines[index].region?.let { prepareFrozenOverlay(image.bitmap, index, it, text) }
    }
