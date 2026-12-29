package io.github.nooobkevin.jpoffline

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val translator by viewModels<TranslatorModel>()
    private val frames = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1
        @Suppress("DEPRECATION")
        val budget = if (deadline > 0) deadline else (1e9 / windowManager.defaultDisplay.refreshRate).toLong()
        translator.frames.record(
            metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
            metrics.getMetric(FrameMetrics.TOTAL_DURATION), budget, dropped,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addOnFrameMetricsAvailableListener(frames, Handler(Looper.getMainLooper()))
        if (savedInstanceState == null) acceptShare(intent)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { TranslatorScreen(translator) }
            }
        }
    }

    override fun onDestroy() {
        window.removeOnFrameMetricsAvailableListener(frames)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptShare(intent)
    }

    private fun acceptShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (uri != null) translator.recognize(uri)
    }
}

@Composable
internal fun BackendPicker(state: TranslatorState, onPick: (BackendPreference) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BackendPreference.entries.forEach { preference ->
            FilterChip(
                selected = state.backendPreference == preference,
                enabled = state.backendPickerEnabled,
                onClick = { onPick(preference) },
                label = { Text(if (preference == BackendPreference.GPU) "GPU (experimental)" else "CPU") },
            )
        }
    }
}

@Composable
private fun TranslatorScreen(translator: TranslatorModel) {
    val state by translator.state.collectAsStateWithLifecycle()
    var imageViewport by remember(state.image?.bitmap) { mutableStateOf<ImageRect?>(null) }
    val context = LocalContext.current
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        it?.let(translator::recognize)
    }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(translator::importModel)
    }
    var cameraOpen by rememberSaveable { mutableStateOf(false) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && state.screen == Screen.Image && !state.busy) cameraOpen = true
        if (!granted) translator.error("Camera permission was denied. You can still pick an image.")
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
        Text("JP Offline Translator", style = MaterialTheme.typography.headlineSmall)
        if (cameraOpen && state.screen == Screen.Image && !state.busy) {
            CameraCapture(onClose = { cameraOpen = false }) {
                cameraOpen = false
                translator.recognizeCapture(it)
            }
            return@Column
        }
        LaunchedEffect(state.screen, state.busy) {
            if (state.screen != Screen.Image || state.busy) cameraOpen = false
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Screen.entries.forEach { screen ->
                if (state.screen == screen) OutlinedButton(onClick = { translator.select(screen) }) {
                    Text(screen.label)
                } else TextButton(onClick = { translator.select(screen) }) { Text(screen.label) }
            }
        }
        HorizontalDivider()
        val scroll = key(state.screen) { rememberScrollState() }
        LaunchedEffect(state.image?.bitmap) {
            if (state.image != null && state.screen == Screen.Image) scroll.scrollTo(0)
        }
        Column(
            Modifier.weight(1f).verticalScroll(scroll).padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.model == null) {
                Text("Set up the translation model", style = MaterialTheme.typography.titleMedium)
                Text("Import the Hy-MT3 1.8B GGUF (~1.35 GB), or push it with adb and check again.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { modelPicker.launch(arrayOf("*/*")) }, enabled = !state.busy) { Text("Import GGUF") }
                    TextButton(onClick = translator::refresh, enabled = !state.busy) { Text("Check again") }
                }
                HorizontalDivider()
            }
            Text("Backend: ${state.backendLabel}")
            BackendPicker(state, translator::preferBackend)
            MetricsSwitch("Performance metrics", state.metricsOptions.enabled, !state.busy, translator::enableMetrics)
            if (state.metricsOptions.enabled || state.screen == Screen.Benchmark) {
                MetricsSwitch("Detailed metrics", state.metricsOptions.detailed, !state.busy, translator::enableDetailedMetrics)
            }
            if (state.screen == Screen.Image || state.screen == Screen.Benchmark) {
                Button(onClick = translator::runFullTest, enabled = !state.busy) { Text(FULL_DEVICE_TEST_LABEL) }
                state.fullDeviceTest?.let { result ->
                    val block = remember(result) { result.copyText() }
                    OutlinedButton(onClick = { copyReport(context, FULL_DEVICE_TEST_LABEL, block) }, enabled = !state.busy) {
                        Text("Copy results")
                    }
                }
            }
            when (state.screen) {
                Screen.Text, Screen.Image -> {
                    val image = state.screen == Screen.Image
                    if (image) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !state.busy,
                                onClick = {
                                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                },
                            ) { Text("Pick image") }
                            OutlinedButton(
                                enabled = !state.busy,
                                onClick = {
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                        PackageManager.PERMISSION_GRANTED
                                    ) {
                                        cameraOpen = true
                                    } else {
                                        cameraPermission.launch(Manifest.permission.CAMERA)
                                    }
                                },
                            ) { Text("Camera") }
                        }
                        state.image?.let { preview ->
                            ImageOverlay(preview, state.imageTranslations, enabled = state.hasLineText) { imageViewport = it }
                            if (!state.hasLineText && state.ocrText.isNotBlank()) {
                                Text("Edited OCR text translates as plain text; the image regions are unchanged.")
                            }
                        }
                        Text("You can also share an image to this app from another app.")
                    } else {
                        Text("Hy-MT3 translates text; it is not a general chatbot.")
                        Text("Enter a phrase, or try: How do I say 'where is the station' politely in Japanese?")
                    }
                    OutlinedTextField(
                        value = if (image) state.ocrText else state.source,
                        onValueChange = if (image) translator::ocrText else translator::source,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(if (image) "Recognized Japanese text (editable)" else "Text or phrase") },
                        minLines = 2,
                        maxLines = 6,
                        enabled = !state.busy,
                    )
                    LanguageMenu(if (image) state.imageTarget else state.textTarget, image, !state.busy) {
                        translator.target(it, image)
                    }
                    Button(
                        enabled = state.model != null && !state.busy && (if (image) state.ocrText else state.source).isNotBlank(),
                        onClick = { translator.translate(image, imageViewport) },
                    ) { Text("Translate") }
                    val output = if (image) state.imageOutput else state.output
                    if (output.isNotEmpty()) {
                        if (image) {
                            TranslatedTextPanel(output, isOverlay = state.hasLineText)
                        } else {
                            Text("Translation", style = MaterialTheme.typography.titleMedium)
                            SelectionContainer { Text(output) }
                        }
                    }
                }
                Screen.Benchmark -> {
                    Text("CPU settings apply on the next CPU run. Reload releases the model, not Android’s file cache.")
                    Text("Fixed Japanese → English prompt", style = MaterialTheme.typography.titleMedium)
                    Text("Turn on Performance metrics to view and copy the last run’s measurements.")
                    val cpu = state.cpuTuning
                    ThreadControl("Decode", state.threads, !state.busy, translator::threads)
                    ThreadControl("Prefill", cpu.batchThreads, !state.busy) { threads ->
                        translator.tuneCpu { it.copy(batchThreads = threads) }
                    }
                    Text("CPU microbatch")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(128, 256, 512).forEach { size ->
                            FilterChip(cpu.microbatch == size, { translator.tuneCpu { it.copy(microbatch = size) } },
                                label = { Text("$size") }, enabled = !state.busy)
                        }
                    }
                    FilterChip(cpu.residentPool, { translator.tuneCpu { it.copy(residentPool = !it.residentPool) } },
                        label = { Text("Keep CPU workers") }, enabled = !state.busy)
                    FilterChip(cpu.bigCores, { translator.tuneCpu { it.copy(bigCores = !it.bigCores) } },
                        label = { Text("Prefer 4 big cores when available") }, enabled = !state.busy)
                    FilterChip(cpu.flashAuto, { translator.tuneCpu { it.copy(flashAuto = !it.flashAuto) } },
                        label = { Text("Flash Attention: ${if (cpu.flashAuto) "Auto" else "Off"}") }, enabled = !state.busy)
                    FilterChip(cpu.extraBuffers, { translator.tuneCpu { it.copy(extraBuffers = !it.extraBuffers) } },
                        label = { Text("CPU weight repack: ${if (cpu.extraBuffers) "On" else "Off"}") },
                        enabled = !state.busy && state.backendPreference == BackendPreference.CPU)
                    Text("Turning this off reloads the CPU model on the next run and may slow translation.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = translator::clearRepackCache, enabled = !state.busy) {
                        Text("Clear repack cache")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { translator.benchmark() }, enabled = state.model != null && !state.busy) {
                            Text("Run benchmark")
                        }
                        OutlinedButton(onClick = { translator.benchmark(reload = true) }, enabled = state.model != null && !state.busy) {
                            Text("Reload & run")
                        }
                    }
                    Button(onClick = translator::runComparison, enabled = !state.busy) { Text("Run comparison") }
                    Text(if (state.model == null) "Import the GGUF before running the comparison."
                        else "15 runs: four CPU settings and one GPU default, each with a reload and two warm runs.")
                    state.comparison?.let { ComparisonPanel(it) }
                    if (state.model != null) {
                        TextButton(onClick = { modelPicker.launch(arrayOf("*/*")) }, enabled = !state.busy) {
                            Text("Replace GGUF")
                        }
                    }
                }
            }
            MetricsPanel(state.visibleMetrics, state.metricsOptions.detailed)
        }
        if (state.status.isNotEmpty() || state.busy) {
            HorizontalDivider()
            Column(Modifier.padding(vertical = 4.dp)) {
                Text(state.status)
                if (state.busy) {
                    val progress = state.progress
                    if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                    TextButton(onClick = translator::cancel, enabled = !state.restoringComparison) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun MetricsSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked = checked, onCheckedChange = change, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = label })
        Text(label)
    }
}

@Composable
internal fun MetricsPanel(metrics: RunMetrics?, detailed: Boolean) {
    if (metrics == null) return
    val context = LocalContext.current
    val block = remember(metrics, detailed) { metrics.copyText(detailed) }
    HorizontalDivider()
    SelectionContainer { Text(block, style = MaterialTheme.typography.bodySmall) }
    OutlinedButton(onClick = { copyReport(context, "Performance metrics", block) }) { Text("Copy metrics") }
}

@Composable
private fun ComparisonPanel(result: ComparisonResult) {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val block = remember(result) { result.copyText() }
    Text("Comparison: ${result.rows.size} completed trials")
    Text(JANK_HINT, style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { copyReport(context, "Benchmark comparison", block) }) { Text("Copy comparison") }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide TSV" else "Show TSV") }
    }
    if (expanded) {
        SelectionContainer {
            Text(block, Modifier.horizontalScroll(rememberScrollState()), softWrap = false, fontFamily = FontFamily.Monospace)
        }
    }
}

private fun copyReport(context: Context, label: String, block: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, block))
}

@Composable
private fun ThreadControl(label: String, threads: Int, enabled: Boolean, change: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { change(threads - 1) }, enabled = enabled && threads > 1) { Text("−") }
        Text("$label threads: $threads", Modifier.padding(top = 12.dp))
        OutlinedButton(onClick = { change(threads + 1) }, enabled = enabled && threads < 8) { Text("+") }
    }
}

@Composable
private fun TranslatedTextPanel(output: String, isOverlay: Boolean) {
    val context = LocalContext.current
    var selection by remember(output) { mutableStateOf(TextFieldValue(output)) }
    val focus = remember { FocusRequester() }
    val title = if (isOverlay) "Translated text" else "Plain-text translation"
    OutlinedTextField(
        value = selection,
        onValueChange = { selection = it },
        label = { Text(title) },
        readOnly = true,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        maxLines = 10,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            focus.requestFocus()
            selection = selection.copy(selection = TextRange(0, output.length))
        }) {
            Text("Select all")
        }
        OutlinedButton(onClick = {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(title, output))
        }) { Text("Copy all") }
    }
}

@Composable
private fun LanguageMenu(target: Language, image: Boolean, enabled: Boolean, select: (Language) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text("Target: ${target.label}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Language.entries.filter { !image || it != Language.Japanese }.forEach { language ->
                DropdownMenuItem(text = { Text(language.label) }, onClick = {
                    expanded = false
                    select(language)
                })
            }
        }
    }
}
