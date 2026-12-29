package io.github.nooobkevin.jpoffline

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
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

private val controlDark = Color(0xd91f2026)
private val controlBorder = Color(0x33ffffff)
private val chrome = Color(0xff141519)
private val blue = Color(0xffa8c7fa)
private val emerald = Color(0xff7dd8a5)
private val pillShape = RoundedCornerShape(26.dp)

@Composable
internal fun LensScreen(
    target: String,
    result: Boolean,
    shutterEnabled: Boolean = false,
    galleryEnabled: Boolean = true,
    translated: Boolean = false,
    hasOverlay: Boolean = translated,
    showingOriginal: Boolean = false,
    flash: Boolean = false,
    flashOn: Boolean = false,
    packNeeded: Boolean = false,
    status: String = "",
    onBack: () -> Unit = {},
    onTorch: () -> Unit = {},
    onTarget: () -> Unit = {},
    onPacks: () -> Unit = {},
    onBenchmark: () -> Unit = {},
    onText: () -> Unit = {},
    onTranslationHelp: () -> Unit = {},
    onToggleOriginal: () -> Unit = {},
    onCapture: () -> Unit = {},
    onGallery: () -> Unit = {},
    onCopy: () -> Unit = {},
    onShare: () -> Unit = {},
    liveEnabled: Boolean = false,
    liveShowing: Boolean = false,
    onLiveToggle: (() -> Unit)? = null,
    hasHyMtModel: Boolean = false,
    stageLabel: String = "",
    stageAccentRefined: Boolean = false,
    refineProgress: Float? = null,
    isRefining: Boolean = false,
    hasRefinedContent: Boolean = false,
    showingDraft: Boolean = false,
    showingRefinedOverlay: Boolean = false,
    onHyMtSettings: (() -> Unit)? = null,
    onRefine: (() -> Unit)? = null,
    onCancelRefine: (() -> Unit)? = null,
    onToggleDraft: (() -> Unit)? = null,
    onStageClick: (() -> Unit)? = null,
    preview: @Composable (Modifier) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color.Black).testTag("translate-screen")) {
        preview(Modifier.matchParentSize())
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xeb000000), Color(0x88000000), Color.Transparent)))
                    .padding(bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                    Row(Modifier.align(Alignment.CenterStart)) {
                        ToolbarIcon(Glyph.Back, "Back", onClick = onBack)
                        if (flash && !result) ToolbarIcon(
                            Glyph.Flash,
                            if (flashOn) "Turn flash off" else "Turn flash on",
                            active = flashOn,
                            onClick = onTorch,
                        )
                    }
                    Text(
                        "JP Offline Lite",
                        Modifier.align(Alignment.Center),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(Modifier.align(Alignment.CenterEnd)) {
                        Box {
                            TextButton(onClick = { menu = true }) { Text("Settings", color = Color.White) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("下載離線語言包") }, onClick = { menu = false; onPacks() })
                                onHyMtSettings?.let { openHyMt ->
                                    DropdownMenuItem(
                                        text = { Text(if (hasHyMtModel) "Hy-MT3 精翻模型（已就緒）" else "Hy-MT3 精翻模型") },
                                        onClick = { menu = false; openHyMt() },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Benchmark / 一鍵完整測試") },
                                    onClick = { menu = false; onBenchmark() },
                                )
                                DropdownMenuItem(text = { Text("Translate typed text") }, onClick = { menu = false; onText() })
                                DropdownMenuItem(
                                    text = { Text("Translation help") },
                                    onClick = { menu = false; onTranslationHelp() },
                                )
                            }
                        }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Japanese →", color = Color(0xd9ffffff), style = MaterialTheme.typography.labelLarge)
                    LanguagePill(target, "Target language", onTarget)
                    if (!result && onHyMtSettings != null) {
                        EngineBadge(
                            label = if (hasHyMtModel) "ML Kit + Hy-MT3" else "ML Kit",
                            accent = if (hasHyMtModel) emerald else Color(0xb3ffffff),
                            onClick = onHyMtSettings,
                        )
                    }
                }
                if (result && stageLabel.isNotBlank()) {
                    StagePill(
                        label = stageLabel,
                        accent = if (stageAccentRefined) emerald else blue,
                        progress = refineProgress,
                        isRefining = isRefining,
                        onClick = onStageClick,
                    )
                }
            }
            Box(Modifier.weight(1f))
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xee141519), chrome)))
                    .padding(top = 20.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (status.isNotBlank()) {
                    Surface(
                        color = controlDark,
                        contentColor = Color.White,
                        shape = pillShape,
                        border = BorderStroke(1.dp, controlBorder),
                    ) {
                        Text(
                            status,
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (result) {
                    if (translated) {
                        Surface(
                            color = controlDark,
                            shape = pillShape,
                            border = BorderStroke(1.dp, controlBorder),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (hasOverlay) {
                                    TextButton(onClick = onToggleOriginal) {
                                        Text(if (showingOriginal) "Translation" else "Original")
                                    }
                                }
                                when {
                                    isRefining && onCancelRefine != null -> {
                                        TextButton(onClick = onCancelRefine) { Text("停止精翻", color = blue) }
                                    }
                                    hasRefinedContent && onToggleDraft != null -> {
                                        TextButton(onClick = onToggleDraft) {
                                            Text(if (showingDraft) "看精翻" else "看初稿", color = emerald)
                                        }
                                    }
                                    hasHyMtModel && onRefine != null -> {
                                        TextButton(onClick = onRefine) { Text("精翻", color = blue) }
                                    }
                                }
                                Button(onClick = onCopy) { Text("Copy") }
                                Button(onClick = onShare) { Text("Share") }
                            }
                        }
                        if (hasOverlay && !showingOriginal) {
                            if (showingRefinedOverlay) {
                                Text(
                                    "Hy-MT3 1.8B 本地精翻",
                                    color = Color(0xb3ffffff),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            } else {
                                GoogleAttribution()
                            }
                        }
                    } else if (isRefining && onCancelRefine != null) {
                        Surface(
                            color = controlDark,
                            shape = pillShape,
                            border = BorderStroke(1.dp, controlBorder),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(onClick = onCancelRefine) { Text("停止精翻", color = blue) }
                            }
                        }
                    } else if (packNeeded) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onPacks) { Text("下載離線語言包") }
                            if (hasHyMtModel && onRefine != null) {
                                TextButton(onClick = onRefine) { Text("使用 Hy-MT3 翻譯", color = blue) }
                            } else if (onHyMtSettings != null) {
                                TextButton(onClick = onHyMtSettings) { Text("匯入 Hy-MT3", color = blue) }
                            }
                        }
                    }
                } else {
                    onLiveToggle?.let { toggle ->
                        Surface(
                            onClick = toggle,
                            color = if (liveEnabled) Color(0x33a8c7fa) else controlDark,
                            contentColor = if (liveEnabled) blue else Color.White,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, if (liveEnabled) blue.copy(alpha = 0.55f) else controlBorder),
                        ) {
                            Text(
                                if (liveEnabled) "Live: on" else "Live: off",
                                Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                    if (liveShowing) GoogleAttribution()
                    Box(Modifier.fillMaxWidth().padding(horizontal = 32.dp)) {
                        Surface(
                            onClick = onGallery,
                            enabled = galleryEnabled,
                            modifier = Modifier.align(Alignment.CenterStart)
                                .size(52.dp).semantics { contentDescription = "Pick image" },
                            shape = CircleShape,
                            color = controlDark,
                            border = BorderStroke(1.dp, controlBorder),
                        ) {
                            Box(contentAlignment = Alignment.Center) { IconGlyph(Glyph.Gallery, Color.White) }
                        }
                        Surface(
                            onClick = onCapture,
                            enabled = shutterEnabled,
                            modifier = Modifier.align(Alignment.Center)
                                .size(78.dp).semantics { contentDescription = "Capture and translate" },
                            shape = CircleShape,
                            color = if (shutterEnabled) Color.White else Color(0xff9a9aa2),
                            border = BorderStroke(3.dp, Color(0x55ffffff)),
                        ) {
                            Box(contentAlignment = Alignment.Center) { IconGlyph(Glyph.Translate, chrome, 34) }
                        }
                        Surface(
                            onClick = onText,
                            modifier = Modifier.align(Alignment.CenterEnd)
                                .size(52.dp).semantics { contentDescription = "Translate typed text" },
                            shape = CircleShape,
                            color = controlDark,
                            border = BorderStroke(1.dp, controlBorder),
                        ) {
                            Box(contentAlignment = Alignment.Center) { IconGlyph(Glyph.TextInput, Color.White) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguagePill(label: String, description: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = controlDark,
        contentColor = Color.White,
        shape = CircleShape,
        border = BorderStroke(1.dp, controlBorder),
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Text(label, Modifier.padding(horizontal = 16.dp, vertical = 9.dp), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun EngineBadge(label: String, accent: Color, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = controlDark,
        contentColor = accent,
        shape = CircleShape,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.4f)),
    ) {
        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun StagePill(
    label: String,
    accent: Color,
    progress: Float?,
    isRefining: Boolean,
    onClick: (() -> Unit)? = null,
) {
    val content: @Composable () -> Unit = {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, color = accent, style = MaterialTheme.typography.labelMedium)
            if (isRefining) {
                val barModifier = Modifier.width(120.dp).height(3.dp).clip(CircleShape)
                if (progress != null && progress > 0f) {
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = barModifier,
                        color = accent,
                        trackColor = Color(0x33ffffff),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = barModifier,
                        color = accent,
                        trackColor = Color(0x33ffffff),
                    )
                }
            }
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            color = controlDark,
            contentColor = Color.White,
            shape = pillShape,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
            content = content,
        )
    } else {
        Surface(
            color = controlDark,
            contentColor = Color.White,
            shape = pillShape,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
            content = content,
        )
    }
}

private enum class Glyph { Back, Flash, Gallery, Translate, TextInput }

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
                Glyph.TextInput -> {
                    line(5f, 6f, 19f, 6f)
                    line(12f, 6f, 12f, 19f)
                    line(9f, 19f, 15f, 19f)
                }
            }
        }
    }
}
