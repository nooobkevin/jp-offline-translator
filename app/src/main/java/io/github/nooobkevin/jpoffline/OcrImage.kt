package io.github.nooobkevin.jpoffline

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.IOException

internal data class OcrImage(val bitmap: Bitmap, val lines: List<OcrLine>) {
    val text: String = lines.joinToString("\n") { it.text.trim() }
}

internal val Bitmap.imageSize: ImageSize get() = ImageSize(width.toFloat(), height.toFloat())

internal suspend fun recognizeJapanese(bitmap: Bitmap, wholeBlocks: Boolean = false): List<OcrLine> {
    val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    return try {
        recognizeJapanese(bitmap, recognizer, wholeBlocks)
    } finally {
        recognizer.close()
    }
}

internal suspend fun recognizeJapanese(
    bitmap: Bitmap,
    recognizer: TextRecognizer,
    wholeBlocks: Boolean,
    includeElements: Boolean = false,
): List<OcrLine> = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().toOcrLines(wholeBlocks, includeElements)

internal fun Text.toOcrLines(wholeBlocks: Boolean, includeElements: Boolean = false): List<OcrLine> =
    textBlocks.flatMapIndexed { block, recognizedBlock ->
        val areas = if (wholeBlocks) {
            listOf(Triple(recognizedBlock.text, recognizedBlock.boundingBox, recognizedBlock.cornerPoints))
        } else {
            recognizedBlock.lines.map { Triple(it.text, it.boundingBox, it.cornerPoints) }
        }
        areas.mapIndexed { index, (text, box, points) ->
            val bounds = box?.let {
                ImageRect(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
            }
            val corners = points.orEmpty().map { ImagePoint(it.x.toFloat(), it.y.toFloat()) }
            OcrLine(
                text,
                box?.left ?: corners.minOfOrNull { it.x.toInt() } ?: 0,
                box?.top ?: corners.minOfOrNull { it.y.toInt() } ?: 0,
                box?.bottom ?: corners.maxOfOrNull { it.y.toInt() } ?: 0,
                overlayRegion(bounds, corners),
                block,
                elements = if (includeElements && !wholeBlocks) recognizedBlock.lines[index].elements.map { element ->
                    OcrElement(element.text, element.boundingBox?.let {
                        ImageRect(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
                    })
                } else emptyList(),
            )
        }
    }

internal fun decodeOcrBitmap(resolver: ContentResolver, uri: Uri, maxEdge: Int = 3072): Bitmap {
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
        inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, maxEdge = maxEdge)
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
