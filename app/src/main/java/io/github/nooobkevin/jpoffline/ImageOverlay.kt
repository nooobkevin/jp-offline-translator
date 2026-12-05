package io.github.nooobkevin.jpoffline

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withSave
import kotlin.math.abs

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun ImageOverlay(
    image: OcrImage,
    translations: Map<Int, String>,
    enabled: Boolean,
    attribution: (@Composable () -> Unit)? = null,
    onViewport: (ImageRect?) -> Unit,
) {
    key(image.bitmap) {
        var translated by rememberSaveable { mutableStateOf(true) }
        var selected by remember { mutableStateOf<Int?>(null) }
        val showOverlay = translated && enabled
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !showOverlay,
                onClick = { translated = false; selected = null },
                label = { Text("Original") },
            )
            FilterChip(
                selected = showOverlay,
                onClick = { translated = true },
                enabled = enabled,
                label = { Text("Translation") },
            )
        }
        val backgrounds = remember(image) { overlayBackgrounds(image) }
        val labels = remember(showOverlay, backgrounds, translations) {
            if (showOverlay) backgrounds.mapNotNull { (box, color) ->
                translations[box.index]?.let { OverlayLabel(box, it, color) }
            } else emptyList()
        }
        val selection = activeOverlaySelection(selected, showOverlay, labels.map { it.box })
        LaunchedEffect(selected, selection) {
            if (selection == null) selected = null
        }
        OverlayPreview(image.bitmap, labels, showOverlay, selection, onViewport) { selected = it }
        if (showOverlay) attribution?.invoke()
        if (selection != null) translations[selection.index]?.let { translation ->
            val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
            ModalBottomSheet(onDismissRequest = { selected = null }) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Line translation", style = MaterialTheme.typography.titleLarge)
                    SelectionContainer {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Original", style = MaterialTheme.typography.labelLarge)
                            Text(image.lines[selection.index].text)
                            Text("Translation", style = MaterialTheme.typography.labelLarge)
                            Text(translation)
                            attribution?.invoke()
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Line translation", translation))
                            selected = null
                        }) { Text("Copy translation") }
                        TextButton(onClick = { selected = null }) { Text("Close") }
                    }
                }
            }
        }
    }
}

internal fun overlayBackgrounds(image: OcrImage) =
    if (image.bitmap.isRecycled) emptyList() else layoutLineBoxes(image.lines.map { it.region }, image.bitmap.imageSize).map { box ->
        box to sampleLineBackground(box.bounds, image.bitmap.width, image.bitmap.height, image.bitmap::getPixel)
    }

internal data class OverlayLabel(val box: OverlayLineBox, val text: String, val background: Int)

private fun memoizeOverlayLayout(layout: (Float) -> List<PreparedOverlay>): (Float) -> List<PreparedOverlay> {
    var lastFloor = Float.NaN
    var overlays = emptyList<PreparedOverlay>()
    return { floor ->
        if (floor != lastFloor) {
            overlays = layout(floor)
            lastFloor = floor
        }
        overlays
    }
}

@Composable
internal fun OverlayPreview(
    bitmap: Bitmap,
    labels: List<OverlayLabel>,
    showOverlay: Boolean,
    selection: OverlayLineBox?,
    onViewport: (ImageRect?) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth().height(340.dp),
    drawToken: Long = 0,
    layoutFrozen: ((Float) -> List<PreparedOverlay>)? = null,
    onPhotoDrawn: () -> Unit = {},
    onOverlayDrawn: () -> Unit = {},
    onTap: (Int) -> Unit,
) {
    if (bitmap.isRecycled) return
    val image = bitmap.imageSize
    val saveTransform = layoutFrozen != null
    val frozenLayout = remember(bitmap, layoutFrozen) { layoutFrozen?.let(::memoizeOverlayLayout) }
    val zoomState = if (!saveTransform) remember { mutableFloatStateOf(1f) }
        else rememberSaveable { mutableFloatStateOf(1f) }
    var zoom by zoomState
    val layoutZoom by remember(zoomState) { derivedStateOf { frozenLayoutZoom(zoom) } }
    val panXState = if (!saveTransform) remember { mutableFloatStateOf(0f) }
        else rememberSaveable { mutableFloatStateOf(0f) }
    val panYState = if (!saveTransform) remember { mutableFloatStateOf(0f) }
        else rememberSaveable { mutableFloatStateOf(0f) }
    var panX by panXState
    var panY by panYState
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val view = ImageSize(viewport.width.toFloat(), viewport.height.toFloat())
    fun fitScale(view: ImageSize) = fitImage(image, view).scale
    fun limits(view: ImageSize, zoom: Float) = fitImage(image, view, zoom).panLimits(view)
    fun clampPan(candidate: ImagePoint, view: ImageSize, zoom: Float): ImagePoint {
        val (maxX, maxY) = limits(view, zoom)
        return ImagePoint(candidate.x.coerceIn(-maxX, maxX), candidate.y.coerceIn(-maxY, maxY))
    }
    fun panScale(view: ImageSize) = if (saveTransform) fitScale(view) else 1f
    fun pan(view: ImageSize, zoom: Float): ImagePoint {
        val scale = panScale(view)
        return clampPan(ImagePoint(panX * scale, panY * scale), view, zoom)
    }
    val visible = fitImage(image, view, zoom).visibleRect(view, pan(view, zoom))
    SideEffect { onViewport(visible) }
    val gestures = rememberTransformableState { zoomChange, panChange, _ ->
        val next = (zoom * zoomChange).coerceIn(1f, 8f)
        val view = ImageSize(viewport.width.toFloat(), viewport.height.toFloat())
        val previous = pan(view, zoom)
        val scale = panScale(view)
        val adjusted = clampPan(ImagePoint(previous.x * next / zoom + panChange.x,
            previous.y * next / zoom + panChange.y), view, next)
        if (scale > 0) {
            panX = adjusted.x / scale
            panY = adjusted.y / scale
        }
        zoom = next
    }
    val hitTest by rememberUpdatedState<(Offset) -> Unit> { tap ->
        val view = ImageSize(viewport.width.toFloat(), viewport.height.toFloat())
        val fit = fitImage(image, view, zoom)
        hitOverlayLine(labels.map { it.box }, fit, pan(view, zoom), ImagePoint(tap.x, tap.y))?.let(onTap)
    }
    val selectionColor = MaterialTheme.colorScheme.primary.toArgb()
    val firstDraw = remember(drawToken) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val firstPhotoDraw = remember(bitmap) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val notifyPhoto by rememberUpdatedState(onPhotoDrawn)
    val notify by rememberUpdatedState(onOverlayDrawn)
    Box(
        modifier.clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .onSizeChanged {
                viewport = it
                if (!saveTransform) {
                    val view = ImageSize(it.width.toFloat(), it.height.toFloat())
                    val clamped = pan(view, zoom)
                    panX = clamped.x
                    panY = clamped.y
                }
            }
            .transformable(
                gestures,
                canPan = { delta ->
                    val view = ImageSize(viewport.width.toFloat(), viewport.height.toFloat())
                    val (maxX, maxY) = limits(view, zoom)
                    if (abs(delta.x) > abs(delta.y)) maxX > 0.5f else maxY > 0.5f
                },
                lockRotationOnZoomPan = true,
            )
            .pointerInput(Unit) { detectTapGestures { hitTest(it) } }
            .semantics { contentDescription = if (showOverlay) "Image with translation overlay" else "Original image" }
            .drawWithCache {
                val view = ImageSize(size.width, size.height)
                val imageRect = RectF(0f, 0f, image.width, image.height)
                val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
                val background = Paint(Paint.ANTI_ALIAS_FLAG)
                val scale = fitScale(view)
                val overlays = if (!showOverlay || scale <= 0f) emptyList()
                    else frozenLayout?.invoke(11.sp.toPx() / (scale * layoutZoom)) ?: labels.map(::prepareOverlay)
                val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = selectionColor
                    style = Paint.Style.STROKE
                }
                onDrawBehind {
                    if (bitmap.isRecycled) return@onDrawBehind
                    val fit = fitImage(image, view, zoom)
                    val pan = pan(view, zoom)
                    val canvas = drawContext.canvas.nativeCanvas
                    canvas.withSave {
                        translate(fit.bounds.left + pan.x, fit.bounds.top + pan.y)
                        scale(fit.scale, fit.scale)
                        clipRect(imageRect)
                        drawBitmap(bitmap, null, imageRect, bitmapPaint)
                        overlays.forEach { drawPreparedOverlay(it, background) }
                        selection?.bounds?.let { (left, top, right, bottom) ->
                            selectionPaint.strokeWidth = 2.dp.toPx() / fit.scale
                            drawRect(left, top, right, bottom, selectionPaint)
                        }
                    }
                    if (firstPhotoDraw.compareAndSet(false, true)) notifyPhoto()
                    if (overlays.isNotEmpty() && firstDraw.compareAndSet(false, true)) notify()
                }
            },
    )
}
internal data class PreparedOverlay(
    val label: OverlayLabel, val text: String, val ink: Paint, val baselineOffset: Float,
    val paragraph: android.text.StaticLayout? = null,
    val placement: OverlayPlacement? = null,
)

internal data class OverlayPlacement(val clip: Path, val transform: Matrix, val size: ImageSize)

internal fun android.graphics.Canvas.drawPreparedOverlay(overlay: PreparedOverlay, background: Paint) {
    val placement = overlay.placement
    if (placement != null) {
        background.isAntiAlias = true
        background.color = overlay.label.background
        drawPath(placement.clip, background)
        withSave {
            clipPath(placement.clip)
            concat(placement.transform)
            val layout = checkNotNull(overlay.paragraph)
            translate(placement.size.width * .04f, (placement.size.height - layout.height) / 2f)
            layout.draw(this)
        }
        return
    }
    val (left, top, right, bottom) = overlay.label.box.bounds
    withSave {
        clipRect(left, top, right, bottom)
        background.color = overlay.label.background
        drawRect(left, top, right, bottom, background)
        val paragraph = overlay.paragraph
        if (paragraph == null) {
            drawText(overlay.text, left + (right - left) * 0.02f,
                (top + bottom) / 2f + overlay.baselineOffset, overlay.ink)
        } else {
            translate(left + (right - left) * .04f, (top + bottom - paragraph.height) / 2f)
            paragraph.draw(this)
        }
    }
}

private val lineWhitespace = Regex("\\s+")

internal fun prepareOverlay(label: OverlayLabel): PreparedOverlay {
    val bounds = label.box.bounds
    val text = label.text.replace(lineWhitespace, " ")
    val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = contrastInk(label.background)
        textSize = 1f
        val metrics = fontMetrics
        textSize = lineFontSize(bounds, metrics.bottom - metrics.top)
        textScaleX = lineWidthScale(bounds, measureText(text))
    }
    val metrics = ink.fontMetrics
    return PreparedOverlay(label, text, ink, -(metrics.top + metrics.bottom) / 2f)
}
