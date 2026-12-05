package io.github.nooobkevin.jpoffline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val controlDark = Color(0xe82a2b31)
private val chrome = Color(0xff17181c)
private val blue = Color(0xffa8c7fa)

@Composable
internal fun LensScreen(
    target: String,
    result: Boolean,
    shutterEnabled: Boolean = false,
    galleryEnabled: Boolean = true,
    translated: Boolean = false,
    hasOverlay: Boolean = translated,
    showingOriginal: Boolean = false,
    history: Boolean = false,
    flash: Boolean = false,
    flashOn: Boolean = false,
    packNeeded: Boolean = false,
    status: String = "",
    onBack: () -> Unit = {},
    onHistory: () -> Unit = {},
    onTorch: () -> Unit = {},
    onTarget: () -> Unit = {},
    onPacks: () -> Unit = {},
    onBenchmark: () -> Unit = {},
    onText: () -> Unit = {},
    onToggleOriginal: () -> Unit = {},
    onCapture: () -> Unit = {},
    onGallery: () -> Unit = {},
    onCopy: () -> Unit = {},
    onShare: () -> Unit = {},
    liveEnabled: Boolean = false,
    liveShowing: Boolean = false,
    onLiveToggle: (() -> Unit)? = null,
    preview: @Composable (Modifier) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color.Black).testTag("translate-screen")) {
        preview(Modifier.matchParentSize())
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Column(
                Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xe6000000), Color.Transparent)))
                    .padding(bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                    Row(Modifier.align(Alignment.CenterStart)) {
                        ToolbarIcon(Glyph.Back, "Back", onClick = onBack)
                        if (flash && !result) ToolbarIcon(Glyph.Flash,
                            if (flashOn) "Turn flash off" else "Turn flash on", active = flashOn, onClick = onTorch)
                    }
                    Text("JP Offline Lite", Modifier.align(Alignment.Center), color = Color.White,
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.align(Alignment.CenterEnd)) {
                        Box {
                            TextButton(onClick = { menu = true }) { Text("Settings", color = Color.White) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("下載離線語言包") }, onClick = { menu = false; onPacks() })
                                if (history) DropdownMenuItem(text = { Text("Last translation") },
                                    onClick = { menu = false; onHistory() })
                                DropdownMenuItem(text = { Text("Benchmark / 一鍵完整測試") },
                                    onClick = { menu = false; onBenchmark() })
                                DropdownMenuItem(text = { Text("Translate typed text") }, onClick = { menu = false; onText() })
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Japanese →", color = Color.White, style = MaterialTheme.typography.labelLarge)
                    LanguagePill(target, "Target language", onTarget)
                }
            }
            Box(Modifier.weight(1f))
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xf417181c), chrome)))
                    .padding(top = 20.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (status.isNotBlank()) {
                    Surface(color = controlDark, contentColor = Color.White, shape = MaterialTheme.shapes.medium) {
                        Text(status, Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (result) {
                    if (translated) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (hasOverlay) TextButton(onClick = onToggleOriginal) {
                                Text(if (showingOriginal) "Translation" else "Original")
                            }
                            Button(onClick = onCopy) { Text("Copy") }
                            Button(onClick = onShare) { Text("Share") }
                        }
                        if (hasOverlay && !showingOriginal) GoogleAttribution()
                    } else if (packNeeded) {
                        Button(onClick = onPacks) { Text("下載離線語言包") }
                    }
                } else {
                    onLiveToggle?.let { toggle ->
                        TextButton(onClick = toggle) { Text(if (liveEnabled) "Live: on" else "Live: off") }
                    }
                    if (liveShowing) GoogleAttribution()
                    Box(Modifier.fillMaxWidth().padding(horizontal = 30.dp)) {
                        Surface(
                            onClick = onGallery, enabled = galleryEnabled, modifier = Modifier.align(Alignment.CenterStart)
                                .size(52.dp).semantics { contentDescription = "Pick image" },
                            shape = CircleShape, color = controlDark,
                        ) {
                            Box(contentAlignment = Alignment.Center) { IconGlyph(Glyph.Gallery, Color.White) }
                        }
                        Surface(
                            onClick = onCapture, enabled = shutterEnabled, modifier = Modifier.align(Alignment.Center)
                                .size(76.dp).semantics { contentDescription = "Capture and translate" },
                            shape = CircleShape, color = if (shutterEnabled) Color.White else Color(0xffb7b7bd),
                        ) {
                            Box(contentAlignment = Alignment.Center) { IconGlyph(Glyph.Translate, chrome, 34) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguagePill(label: String, description: String, onClick: () -> Unit) {
    Surface(onClick = onClick, color = controlDark, contentColor = Color.White, shape = CircleShape,
        modifier = Modifier.semantics { contentDescription = description }) {
        Text(label, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.labelLarge)
    }
}

private enum class Glyph { Back, Flash, Gallery, Translate }

@Composable
private fun ToolbarIcon(glyph: Glyph, label: String, active: Boolean = false, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = label }) {
        IconGlyph(glyph, if (active) blue else Color.White)
    }
}

@Composable
private fun IconGlyph(glyph: Glyph, color: Color, edge: Int = 24) {
    Canvas(Modifier.size(edge.dp)) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            fun line(left: Float, top: Float, right: Float, bottom: Float) =
                drawLine(color, Offset(left, top), Offset(right, bottom), strokeWidth = 2f, cap = StrokeCap.Round)
            when (glyph) {
                Glyph.Back -> {
                    line(20f, 12f, 4f, 12f)
                    line(4f, 12f, 11f, 5f)
                    line(4f, 12f, 11f, 19f)
                }
                Glyph.Flash -> {
                    line(13f, 3f, 6f, 13f)
                    line(6f, 13f, 12f, 13f)
                    line(12f, 13f, 11f, 21f)
                    line(11f, 21f, 18f, 11f)
                    line(18f, 11f, 12f, 11f)
                    line(12f, 11f, 13f, 3f)
                }
                Glyph.Gallery -> {
                    drawRect(color, Offset(3f, 4f), Size(18f, 16f), style = Stroke(2f))
                    drawCircle(color, 1.5f, Offset(8f, 9f))
                    line(4f, 18f, 10f, 13f)
                    line(10f, 13f, 13f, 16f)
                    line(13f, 16f, 17f, 11f)
                    line(17f, 11f, 20f, 14f)
                }
                Glyph.Translate -> {
                    line(3f, 6f, 13f, 6f)
                    line(8f, 3.5f, 8f, 6f)
                    line(11f, 6f, 9f, 11f)
                    line(9f, 11f, 4f, 15f)
                    line(5f, 9f, 11f, 14f)
                    line(13f, 20f, 17f, 10f)
                    line(17f, 10f, 21f, 20f)
                    line(14.5f, 17f, 19.5f, 17f)
                }
            }
        }
    }
}
