package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withSave
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun ImageOverlay(image: OcrImage, translations: Map<Int, String>, enabled: Boolean) {
    key(image.bitmap) {
        var translated by rememberSaveable { mutableStateOf(true) }
        val showOverlay = translated && enabled
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !showOverlay, onClick = { translated = false }, label = { Text("Original") })
            FilterChip(
                selected = showOverlay,
                onClick = { translated = true },
                enabled = enabled,
                label = { Text("Translation") },
            )
        }
        val labels = if (showOverlay) translations.mapNotNull { (index, text) ->
            image.blocks[index].region?.let { it to text }
        } else emptyList()
        OverlayPreview(image.bitmap, labels, showOverlay)
    }
}

@Composable
private fun OverlayPreview(bitmap: Bitmap, labels: List<Pair<ImageQuad, String>>, showOverlay: Boolean) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    fun panLimits(scale: Float): ImagePoint {
        val view = ImageSize(viewport.width.toFloat(), viewport.height.toFloat())
        return fitImage(bitmap.imageSize, view, scale).panLimits(view)
    }
    fun clampPan(candidate: Offset, scale: Float): Offset {
        val (maxX, maxY) = panLimits(scale)
        return Offset(candidate.x.coerceIn(-maxX, maxX), candidate.y.coerceIn(-maxY, maxY))
    }
    val gestures = rememberTransformableState { zoomChange, panChange, _ ->
        val next = (zoom * zoomChange).coerceIn(1f, 8f)
        pan = clampPan(pan * (next / zoom) + panChange, next)
        zoom = next
    }
    Box(
        Modifier.fillMaxWidth().height(340.dp).clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .onSizeChanged {
                viewport = it
                pan = clampPan(pan, zoom)
            }
            .transformable(
                gestures,
                canPan = { delta ->
                    val (maxX, maxY) = panLimits(zoom)
                    if (abs(delta.x) > abs(delta.y)) maxX > 0.5f else maxY > 0.5f
                },
                lockRotationOnZoomPan = true,
            )
            .semantics { contentDescription = if (showOverlay) "Image with translation overlay" else "Original image" }
            .drawWithCache {
                val fit = fitImage(bitmap.imageSize, ImageSize(size.width, size.height), zoom)
                val rect = fit.bounds.run { RectF(left, top, right, bottom) }
                val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEBFFF9EA.toInt() }
                val minText = 12.sp.toPx().roundToInt().coerceAtLeast(1)
                val maxText = 64.sp.toPx().roundToInt()
                val overlays = labels.mapNotNull { (quad, text) ->
                    prepareOverlay(quad.map(fit::map), text, minText, maxText)
                }
                onDrawBehind {
                    val canvas = drawContext.canvas.nativeCanvas
                    canvas.withSave {
                        translate(pan.x, pan.y)
                        clipRect(rect)
                        drawBitmap(bitmap, null, rect, bitmapPaint)
                        overlays.forEach { overlay ->
                            withSave {
                                concat(overlay.matrix)
                                clipRect(0f, 0f, overlay.size.width, overlay.size.height)
                                drawRect(0f, 0f, overlay.size.width, overlay.size.height, background)
                                translate(
                                    (overlay.size.width - overlay.layout.width) / 2,
                                    (overlay.size.height - overlay.layout.height) / 2,
                                )
                                overlay.layout.draw(this)
                            }
                        }
                    }
                }
            },
    )
}

private data class PreparedOverlay(val matrix: Matrix, val size: ImageSize, val layout: StaticLayout)

private fun prepareOverlay(quad: ImageQuad, text: String, minimum: Int, maximum: Int): PreparedOverlay? {
    val area = quad.layoutSize
    val padding = min(area.width, area.height) * 0.06f
    val width = (area.width - padding * 2).toInt()
    val height = (area.height - padding * 2).toInt()
    if (width <= 0 || height <= 0) return null
    fun layout(size: Int, lines: Int? = null): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size.toFloat()
            color = Color.BLACK
        }
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
        if (lines != null) builder.setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
        return builder.build()
    }
    val measured = mutableMapOf<Int, StaticLayout>()
    val fitted = fitOverlayText(minimum, maximum, height) { size ->
        val candidate = measured.getOrPut(size) { layout(size) }
        IntArray(candidate.lineCount) { candidate.getLineBottom(it) }
    } ?: return null
    val full = measured.getValue(fitted.sizePx)
    val final = if (fitted.maxLines == null) full
    else {
        if (full.paint.measureText("…") > width) return null
        var lines = fitted.maxLines
        var clipped = layout(fitted.sizePx, lines)
        while (clipped.height > height && lines > 1) {
            clipped = layout(fitted.sizePx, --lines)
        }
        clipped
    }
    if (final.height > height) return null
    val source = ImageRect(0f, 0f, area.width, area.height).quad().points.toCoordinates()
    val matrix = Matrix()
    if (!matrix.setPolyToPoly(source, 0, quad.points.toCoordinates(), 0, 4)) return null
    return PreparedOverlay(matrix, area, final)
}
