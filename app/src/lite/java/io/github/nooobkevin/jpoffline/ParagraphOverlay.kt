package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.text.LineBreaker
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.floor
import kotlin.math.roundToInt

private val whitespace = Regex("""\s+""")

internal fun prepareParagraphOverlay(label: OverlayLabel, placement: OverlayPlacement? = null): PreparedOverlay {
    return checkNotNull(fitParagraphOverlay(label, placement, .25f))
}

private fun paragraphLayout(label: OverlayLabel, text: String, width: Int, fontSize: Float, maxLines: Int): StaticLayout {
    val ink = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = contrastInk(label.background)
        textSize = fontSize
    }
    return StaticLayout.Builder.obtain(text, 0, text.length, ink, width)
        .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE).setIncludePad(false).apply {
            if (maxLines < Int.MAX_VALUE) setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END)
        }.build()
}

private fun fitParagraphOverlay(label: OverlayLabel, placement: OverlayPlacement?, minFontPx: Float): PreparedOverlay? {
    val size = placement?.size ?: label.box.bounds.size
    val width = (size.width * .92f).toInt().coerceAtLeast(1)
    val text = label.text.trim().replace(whitespace, " ")
    fun layout(fontSize: Float, maxLines: Int = Int.MAX_VALUE) =
        paragraphLayout(label, text, width, fontSize, maxLines)
    fun StaticLayout.fits() = this.height <= size.height * .92f &&
        (0 until lineCount).all { getLineWidth(it) <= width }
    var lower = minFontPx
    var upper = (size.height * .78f).coerceAtLeast(lower)
    var fit = layout(upper)
    if (!fit.fits()) {
        fit = layout(lower)
        if (fit.fits()) {
            repeat(7) {
                val fontSize = (lower + upper) / 2f
                val candidate = layout(fontSize)
                if (candidate.fits()) {
                    lower = fontSize
                    fit = candidate
                } else upper = fontSize
            }
        } else if (placement != null) {
            if (fit.paint.measureText("…") > width) return null
            val lineHeight = fit.getLineBottom(0).coerceAtLeast(1)
            var maxLines = floor(size.height * .92f / lineHeight).toInt().coerceAtMost(fit.lineCount)
            if (maxLines == 0) return null
            fit = layout(lower, maxLines)
            while (!fit.fits() && maxLines > 1) fit = layout(lower, --maxLines)
            if (!fit.fits()) return null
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

internal data class FrozenOverlay(val label: OverlayLabel, val placement: OverlayPlacement)

internal data class FrozenRows(val image: ImageSize, val occupied: List<OverlayLineBox>, val overlays: List<FrozenOverlay>) {
    fun layout(minFontPx: Float): List<PreparedOverlay> = buildList {
        for ((label, placement) in overlays) {
            val fit = fitParagraphOverlay(label, placement, minFontPx)
            if (fit != null) {
                add(fit)
                continue
            }
            val width = (placement.size.width * .92f).toInt().coerceAtLeast(1)
            val line = paragraphLayout(label, label.text, width, minFontPx, 1)
            val height = (line.height + 1) / .92f
            val expanded = expandPlacement(placement, height) ?: continue
            val bounds = expanded.second
            if (bounds.left < 0f || bounds.top < 0f || bounds.right > image.width || bounds.bottom > image.height ||
                occupied.any { it.index != label.box.index && it.bounds.intersect(bounds) != null } ||
                any { it.label.box.bounds.intersect(bounds) != null }
            ) continue
            val expandedLabel = label.copy(box = label.box.copy(bounds = bounds))
            fitParagraphOverlay(expandedLabel, expanded.first, minFontPx)?.let(::add)
        }
    }
}

private fun expandPlacement(original: OverlayPlacement, height: Float): Pair<OverlayPlacement, ImageRect>? {
    val size = original.size
    if (height <= size.height) return null
    val padding = (height - size.height) / 2f
    val points = ImageRect(0f, -padding, size.width, size.height + padding).quad().points.toCoordinates()
    original.transform.mapPoints(points)
    val corners = points.toList().chunked(2).map { (x, y) -> ImagePoint(x, y) }
    return placement(corners, ImageSize(size.width, height))?.let {
        it to ImageRect(corners.minOf { point -> point.x }, corners.minOf { point -> point.y },
            corners.maxOf { point -> point.x }, corners.maxOf { point -> point.y })
    }
}

private fun placement(corners: List<ImagePoint>, size: ImageSize): OverlayPlacement? {
    if (corners.any { !it.x.isFinite() || !it.y.isFinite() }) return null
    val transform = Matrix()
    val source = ImageRect(0f, 0f, size.width, size.height).quad().points
    if (!transform.setPolyToPoly(source.toCoordinates(), 0, corners.toCoordinates(), 0, 4)) return null
    val clip = Path().apply {
        moveTo(corners.first().x, corners.first().y)
        corners.drop(1).forEach { lineTo(it.x, it.y) }
        close()
    }
    return OverlayPlacement(clip, transform, size)
}

internal fun prepareFrozenOverlay(bitmap: Bitmap, index: Int, quad: ImageQuad, text: String): FrozenOverlay? {
    if (bitmap.isRecycled) return null
    val width = bitmap.width
    val height = bitmap.height
    val box = quad.bounds.intersect(ImageRect(0f, 0f, width.toFloat(), height.toFloat()))
        ?.let { OverlayLineBox(index, it) } ?: return null
    val size = quad.layoutSize
    if (minOf(size.width, size.height) < 1f) return null
    val corners = quad.points
    val vertical = size.height >= size.width * 1.55f
    val destination = if (vertical) corners.drop(1) + corners.take(1) else corners
    val layoutSize = if (vertical) ImageSize(size.height, size.width) else size
    val placement = placement(destination, layoutSize) ?: return null
    val color = try {
        sampleQuadBackground(quad, width, height, bitmap::getPixel)
    } catch (error: IllegalStateException) {
        if (bitmap.isRecycled) return null else throw error
    }
    return FrozenOverlay(OverlayLabel(box, text, color), placement)
}

internal fun prepareFrozenRows(image: OcrImage, rows: List<TranslatedRow>): FrozenRows? {
    if (image.bitmap.isRecycled) return null
    val size = image.bitmap.imageSize
    val bounds = ImageRect(0f, 0f, size.width, size.height)
    val occupied = image.lines.mapIndexedNotNull { index, line ->
        line.region?.bounds?.intersect(bounds)?.let { OverlayLineBox(index, it) }
    }
    val overlays = rows.mapNotNull { (index, text) ->
        image.lines.getOrNull(index)?.region?.let { prepareFrozenOverlay(image.bitmap, index, it, text) }
    }
    return FrozenRows(size, occupied, overlays)
}
