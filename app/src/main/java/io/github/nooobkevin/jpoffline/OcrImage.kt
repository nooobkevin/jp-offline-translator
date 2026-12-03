package io.github.nooobkevin.jpoffline

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.IOException

internal data class OcrImage(val bitmap: Bitmap, val blocks: List<OcrBlock>) {
    val text: String = blocks.joinToString("\n\n") { it.text.trim() }
}

internal val Bitmap.imageSize: ImageSize get() = ImageSize(width.toFloat(), height.toFloat())

internal fun decodeOcrBitmap(resolver: ContentResolver, uri: Uri): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    check(bounds.outWidth > 0 && bounds.outHeight > 0) { "Could not read the selected image." }
    val orientation = try {
        resolver.openInputStream(uri)?.use {
            ExifOrientation.fromTag(ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1))
        } ?: ExifOrientation.Normal
    } catch (_: IOException) {
        ExifOrientation.Normal
    }
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, maxEdge = 3072)
    }
    val sampled = checkNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }) {
        "Could not decode the selected image."
    }
    if (orientation == ExifOrientation.Normal) return sampled
    val size = sampled.imageSize
    val anchors = listOf(ImagePoint(0f, 0f), ImagePoint(size.width, 0f), ImagePoint(0f, size.height))
    val mapped = anchors.map { orientation.apply(it, size) }
    val matrix = Matrix().apply {
        setPolyToPoly(anchors.toCoordinates(), 0, mapped.toCoordinates(), 0, anchors.size)
    }
    return Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, false).also {
        if (it !== sampled) sampled.recycle()
    }
}

internal fun List<ImagePoint>.toCoordinates(): FloatArray =
    flatMap { listOf(it.x, it.y) }.toFloatArray()
