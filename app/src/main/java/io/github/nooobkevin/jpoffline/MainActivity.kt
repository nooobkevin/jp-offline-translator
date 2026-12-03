package io.github.nooobkevin.jpoffline

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private val translator by viewModels<TranslatorModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) acceptShare(intent)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { TranslatorScreen(translator) }
            }
        }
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
private fun TranslatorScreen(translator: TranslatorModel) {
    val state by translator.state.collectAsStateWithLifecycle()
    var imageViewport by remember(state.image?.bitmap) { mutableStateOf<ImageRect?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        it?.let(translator::recognize)
    }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(translator::importModel)
    }
    var pendingCamera by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) pendingCamera?.let { translator.recognize(Uri.parse(it)) }
        pendingCamera = null
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp)) {
        Text("JP Offline Translator", style = MaterialTheme.typography.headlineSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Screen.entries.forEach { screen ->
                if (state.screen == screen) OutlinedButton(onClick = { translator.select(screen) }) {
                    Text(screen.label)
                } else TextButton(onClick = { translator.select(screen) }) { Text(screen.label) }
            }
        }
        HorizontalDivider()
        val scroll = rememberScrollState()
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
            Text("Backend: ${state.actualBackend ?: "No model loaded"}")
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
                                    scope.launch {
                                        try {
                                            val uri = withContext(Dispatchers.IO) {
                                                val directory = File(context.cacheDir, "camera")
                                                directory.mkdirs()
                                                FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.camera",
                                                    File(directory, "capture.jpg"),
                                                )
                                            }
                                            pendingCamera = uri.toString()
                                            camera.launch(uri)
                                        } catch (_: ActivityNotFoundException) {
                                            pendingCamera = null
                                            translator.error("No system camera app is available.")
                                        }
                                    }
                                },
                            ) { Text("Take photo") }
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
                    if (image) state.image?.let { preview ->
                        if (!state.hasLineText && state.ocrText.isNotBlank()) {
                            Text("Edited OCR text translates as plain text; the image regions are unchanged.")
                        }
                        ImageOverlay(preview, state.imageTranslations, enabled = state.hasLineText) { imageViewport = it }
                    }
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
                    Text("Preferred backend", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BackendPreference.entries.forEach { preference ->
                            FilterChip(
                                selected = state.backendPreference == preference,
                                onClick = { translator.preferBackend(preference) },
                                enabled = !state.busy,
                                label = { Text(if (preference == BackendPreference.GPU) "GPU (experimental)" else "CPU") },
                            )
                        }
                    }
                    Text("CPU settings apply on the next CPU run. Reload releases the model, not Android’s file cache.")
                    Text("Fixed Japanese → English prompt", style = MaterialTheme.typography.titleMedium)
                    Text("The model stays loaded unless Android reclaims memory. Benchmarks report the most recent model load.")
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { translator.benchmark() }, enabled = state.model != null && !state.busy) {
                            Text("Run benchmark")
                        }
                        OutlinedButton(onClick = { translator.benchmark(reload = true) }, enabled = state.model != null && !state.busy) {
                            Text("Reload & run")
                        }
                    }
                    if (state.benchmark.isNotEmpty()) {
                        SelectionContainer { Text(state.benchmark) }
                        OutlinedButton(onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("Benchmark results", state.benchmark))
                        }) { Text("Copy results") }
                    }
                    if (state.model != null) {
                        TextButton(onClick = { modelPicker.launch(arrayOf("*/*")) }, enabled = !state.busy) {
                            Text("Replace GGUF")
                        }
                    }
                }
            }
        }
        if (state.status.isNotEmpty() || state.busy) {
            HorizontalDivider()
            Column(Modifier.padding(vertical = 4.dp)) {
                Text(state.status)
                if (state.busy) {
                    val progress = state.progress
                    if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                    TextButton(onClick = translator::cancel) { Text("Cancel") }
                }
            }
        }
    }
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
