package io.github.nooobkevin.jpoffline

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.nativeCanvas

internal data class LiveLayer(val viewport: ImageSize, val overlays: List<PreparedOverlay>)

@Composable
internal fun LiveOverlay(layer: LiveLayer, modifier: Modifier) {
    val background = remember { Paint() }
    Canvas(modifier.clipToBounds()) {
        if (layer.viewport == ImageSize(size.width, size.height)) {
            val canvas = drawContext.canvas.nativeCanvas
            layer.overlays.forEach { canvas.drawPreparedOverlay(it, background) }
        }
    }
}
