package io.github.nooobkevin.jpoffline

import kotlin.math.hypot
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

internal data class ImagePoint(val x: Float, val y: Float) {
    fun distanceTo(other: ImagePoint): Float = hypot(x - other.x, y - other.y)
}

internal data class ImageSize(val width: Float, val height: Float)

internal data class ImageRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val size get() = ImageSize(right - left, bottom - top)
    val center get() = ImagePoint((left + right) / 2f, (top + bottom) / 2f)

    fun intersect(other: ImageRect): ImageRect? =
        ImageRect(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))
            .takeIf { it.size.width > 0f && it.size.height > 0f }

    fun contains(point: ImagePoint) = point.x >= left && point.x < right && point.y >= top && point.y < bottom

    fun quad() = ImageQuad(
        ImagePoint(left, top), ImagePoint(right, top), ImagePoint(right, bottom), ImagePoint(left, bottom),
    )
}

internal data class ImageQuad(
    val topLeft: ImagePoint,
    val topRight: ImagePoint,
    val bottomRight: ImagePoint,
    val bottomLeft: ImagePoint,
) {
    val points get() = listOf(topLeft, topRight, bottomRight, bottomLeft)
    val bounds get() = points.let { vertices ->
        ImageRect(vertices.minOf { it.x }, vertices.minOf { it.y }, vertices.maxOf { it.x }, vertices.maxOf { it.y })
    }

    val layoutSize get() = ImageSize(
        min(topLeft.distanceTo(topRight), bottomLeft.distanceTo(bottomRight)),
        min(topLeft.distanceTo(bottomLeft), topRight.distanceTo(bottomRight)),
    )

    fun map(transform: (ImagePoint) -> ImagePoint) =
        ImageQuad(transform(topLeft), transform(topRight), transform(bottomRight), transform(bottomLeft))
}

internal fun overlayRegion(box: ImageRect?, corners: List<ImagePoint>): ImageQuad? {
    if (corners.size == 4 && corners.indices.all { index ->
            val first = corners[index]
            val next = corners[(index + 1) % 4]
            val last = corners[(index + 2) % 4]
            (next.x - first.x) * (last.y - next.y) - (next.y - first.y) * (last.x - next.x) > 0f
        }
    ) {
        return ImageQuad(corners[0], corners[1], corners[2], corners[3])
    }
    return box?.takeIf { it.size.width > 0 && it.size.height > 0 }?.quad()
}

internal enum class ExifOrientation(val tag: Int) {
    Normal(1), MirrorHorizontal(2), Rotate180(3), MirrorVertical(4),
    Transpose(5), Rotate90(6), Transverse(7), Rotate270(8);

    fun apply(point: ImagePoint, size: ImageSize): ImagePoint = when (this) {
        Normal -> point
        MirrorHorizontal -> ImagePoint(size.width - point.x, point.y)
        Rotate180 -> ImagePoint(size.width - point.x, size.height - point.y)
        MirrorVertical -> ImagePoint(point.x, size.height - point.y)
        Transpose -> ImagePoint(point.y, point.x)
        Rotate90 -> ImagePoint(size.height - point.y, point.x)
        Transverse -> ImagePoint(size.height - point.y, size.width - point.x)
        Rotate270 -> ImagePoint(point.y, size.width - point.x)
    }

    fun uprightSize(size: ImageSize): ImageSize =
        if (tag >= 5) ImageSize(size.height, size.width) else size

    companion object {
        fun fromTag(tag: Int): ExifOrientation = entries.firstOrNull { it.tag == tag } ?: Normal
    }
}

internal fun imageSampleSize(width: Int, height: Int, maxEdge: Int): Int {
    require(width > 0 && height > 0 && maxEdge > 0)
    val longest = maxOf(width, height)
    var sample = 1
    while ((longest - 1L) / sample + 1 > maxEdge) sample *= 2
    return sample
}

internal data class ImageFit(val bounds: ImageRect, val scale: Float) {
    fun map(point: ImagePoint) = ImagePoint(bounds.left + point.x * scale, bounds.top + point.y * scale)

    fun panLimits(viewport: ImageSize) = ImagePoint(
        ((bounds.size.width - viewport.width) / 2).coerceAtLeast(0f),
        ((bounds.size.height - viewport.height) / 2).coerceAtLeast(0f),
    )

    fun unmap(point: ImagePoint, pan: ImagePoint) =
        ImagePoint((point.x - pan.x - bounds.left) / scale, (point.y - pan.y - bounds.top) / scale)

    fun visibleRect(viewport: ImageSize, pan: ImagePoint): ImageRect? {
        if (scale <= 0f) return null
        val topLeft = unmap(ImagePoint(0f, 0f), pan)
        val bottomRight = unmap(ImagePoint(viewport.width, viewport.height), pan)
        return ImageRect(topLeft.x, topLeft.y, bottomRight.x, bottomRight.y)
    }
}

internal fun frozenLayoutZoom(zoom: Float): Float = (zoom * 4).toInt() / 4f

internal fun fitImage(bitmap: ImageSize, viewport: ImageSize, zoom: Float = 1f): ImageFit {
    val scale = min(viewport.width / bitmap.width, viewport.height / bitmap.height) * zoom
    val width = bitmap.width * scale
    val height = bitmap.height * scale
    val left = (viewport.width - width) / 2
    val top = (viewport.height - height) / 2
    return ImageFit(ImageRect(left, top, left + width, top + height), scale)
}

internal data class OverlayLineBox(val index: Int, val bounds: ImageRect)

internal fun activeOverlaySelection(index: Int?, translated: Boolean, boxes: List<OverlayLineBox>): OverlayLineBox? =
    if (translated && index != null) boxes.firstOrNull { it.index == index } else null

internal fun layoutLineBoxes(regions: List<ImageQuad?>, image: ImageSize): List<OverlayLineBox> {
    val imageBounds = ImageRect(0f, 0f, image.width, image.height)
    val boxes = regions.mapIndexedNotNull { index, region ->
        region?.bounds?.intersect(imageBounds)?.let { OverlayLineBox(index, it) }
    }.toMutableList()
    for (first in boxes.indices) {
        for (second in first + 1 until boxes.size) {
            val firstBox = boxes[first].bounds
            val secondBox = boxes[second].bounds
            val overlap = firstBox.intersect(secondBox) ?: continue
            val firstCenter = firstBox.center
            val secondCenter = secondBox.center
            val across = abs(firstCenter.x - secondCenter.x) / min(firstBox.size.width, secondBox.size.width)
            val down = abs(firstCenter.y - secondCenter.y) / min(firstBox.size.height, secondBox.size.height)
            val horizontal = across > down
            fun trim(box: ImageRect, earlier: Boolean): ImageRect = when {
                horizontal && earlier -> box.copy(right = overlap.center.x)
                horizontal -> box.copy(left = overlap.center.x)
                earlier -> box.copy(bottom = overlap.center.y)
                else -> box.copy(top = overlap.center.y)
            }
            val firstEarlier = if (horizontal) firstCenter.x <= secondCenter.x else firstCenter.y <= secondCenter.y
            boxes[first] = boxes[first].copy(bounds = trim(firstBox, firstEarlier))
            boxes[second] = boxes[second].copy(bounds = trim(secondBox, !firstEarlier))
        }
    }
    return boxes
}

internal fun lineFontSize(bounds: ImageRect, emHeight: Float): Float = bounds.size.height * 0.84f / emHeight

internal fun lineWidthScale(bounds: ImageRect, textWidth: Float): Float =
    if (textWidth <= 0f) 1f else min(1f, bounds.size.width * 0.96f / textWidth)

internal fun hitOverlayLine(
    boxes: List<OverlayLineBox>,
    fit: ImageFit,
    pan: ImagePoint,
    tap: ImagePoint,
): Int? {
    if (fit.scale <= 0f) return null
    val point = fit.unmap(tap, pan)
    return boxes.firstOrNull { it.bounds.contains(point) }?.index
}

internal fun sampleLineBackground(
    bounds: ImageRect,
    width: Int,
    height: Int,
    pixel: (Int, Int) -> Int,
): Int {
    val distance = (bounds.size.height * 0.16f).coerceIn(1f, 6f)
    val left = floor(bounds.left - distance).toInt()
    val right = ceil(bounds.right + distance).toInt()
    val top = floor(bounds.top - distance).toInt()
    val bottom = ceil(bounds.bottom + distance).toInt()
    val pixels = mutableListOf<Int>()
    fun add(column: Int, row: Int) {
        if (column in 0 until width && row in 0 until height) pixels += pixel(column, row)
    }
    for (step in 0..16) {
        val column = left + (right - left) * step / 16
        val row = top + (bottom - top) * step / 16
        add(column, top)
        add(column, bottom)
        add(left, row)
        add(right, row)
    }
    if (pixels.isEmpty()) return pixel(bounds.center.x.toInt().coerceIn(0, width - 1), bounds.center.y.toInt().coerceIn(0, height - 1)) or 0xff000000.toInt()
    fun median(shift: Int) = pixels.map { it ushr shift and 0xff }.sorted()[pixels.size / 2] shl shift
    return 0xff000000.toInt() or median(16) or median(8) or median(0)
}

internal fun contrastInk(color: Int): Int {
    fun channel(shift: Int): Double {
        val srgb = (color ushr shift and 0xff) / 255.0
        return if (srgb <= 0.04045) srgb / 12.92 else Math.pow((srgb + 0.055) / 1.055, 2.4)
    }
    val luminance = 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    return if (luminance >= 0.179) 0xff000000.toInt() else 0xffffffff.toInt()
}
