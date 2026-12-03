package io.github.nooobkevin.jpoffline

import kotlin.math.hypot
import kotlin.math.min

internal data class ImagePoint(val x: Float, val y: Float) {
    fun distanceTo(other: ImagePoint): Float = hypot(x - other.x, y - other.y)
}

internal data class ImageSize(val width: Float, val height: Float)

internal data class ImageRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val size get() = ImageSize(right - left, bottom - top)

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
}

internal fun fitImage(bitmap: ImageSize, viewport: ImageSize, zoom: Float = 1f): ImageFit {
    val scale = min(viewport.width / bitmap.width, viewport.height / bitmap.height) * zoom
    val width = bitmap.width * scale
    val height = bitmap.height * scale
    val left = (viewport.width - width) / 2
    val top = (viewport.height - height) / 2
    return ImageFit(ImageRect(left, top, left + width, top + height), scale)
}

internal data class OverlayTextFit(val sizePx: Int, val maxLines: Int? = null)

internal fun fitOverlayText(
    minimumPx: Int,
    maximumPx: Int,
    heightPx: Int,
    lineBottoms: (sizePx: Int) -> IntArray,
): OverlayTextFit? {
    if (heightPx < minimumPx || maximumPx < minimumPx) return null
    val minimumLines = lineBottoms(minimumPx)
    if (minimumLines.last() > heightPx) {
        val visibleLines = minimumLines.count { it <= heightPx }
        return if (visibleLines > 0) OverlayTextFit(minimumPx, visibleLines) else null
    }
    var low = minimumPx
    var high = maximumPx
    while (low < high) {
        val middle = low + (high - low + 1) / 2
        if (lineBottoms(middle).last() <= heightPx) low = middle else high = middle - 1
    }
    return OverlayTextFit(low)
}
