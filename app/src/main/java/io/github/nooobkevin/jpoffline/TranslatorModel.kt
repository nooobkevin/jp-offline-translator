package io.github.nooobkevin.jpoffline

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.util.Locale

private const val MODEL_NAME = "Hy-MT3-1.8B-Q4_K_M.gguf"
private const val BENCHMARK_TEXT = "すみません、駅はどこですか？"
private const val TEXT_TARGET = "text_target"
private const val IMAGE_TARGET = "image_target"
private val arm64 = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

enum class Screen(val label: String) { Text("Text"), Image("Image"), Benchmark("Benchmark") }

internal data class TranslatorState(
    val screen: Screen = Screen.Text,
    val model: String? = null,
    val busy: Boolean = false,
    val status: String = "",
    val progress: Float? = null,
    val source: String = "",
    val ocrText: String = "",
    val output: String = "",
    val imageOutput: String = "",
    val image: OcrImage? = null,
    val imageTranslations: Map<Int, String> = emptyMap(),
    val benchmark: String = "",
    val backendPreference: BackendPreference = DEFAULT_BACKEND,
    val actualBackend: String? = null,
    val backendSwitching: Boolean = false,
    val lastFrames: TranslationFrameResult? = null,
    val textTarget: Language = preferredLanguage(null),
    val imageTarget: Language = preferredLanguage(null),
    val threads: Int = 4,
    val cpuTuning: CpuTuning = CpuTuning(),
) {
    val hasLineText get() = image?.text == ocrText && ocrText.isNotBlank()
    val backendPickerEnabled get() = !busy && !backendSwitching
    val backendLabel get() = when {
        backendSwitching -> "Switching to ${backendPreference.name}…"
        actualBackend != null -> actualBackend
        else -> "${backendPreference.name} selected (no model loaded)"
    }

    fun changeBackendIfIdle(preference: BackendPreference, change: () -> Unit) {
        if (backendPickerEnabled && backendPreference != preference) change()
    }
}

class TranslatorModel(private val app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("inference", Context.MODE_PRIVATE)
    private val backendPreferences = object : BackendPreferences {
        override fun read(key: String): String? = preferences.getString(key, null)
        override fun update(key: String, value: String, removeKey: String) {
            preferences.edit().remove(removeKey).putString(key, value).apply()
        }
    }
    private val mutable = MutableStateFlow(TranslatorState(
        backendPreference = migrateBackendPreference(backendPreferences),
        textTarget = preferredLanguage(preferences.getString(TEXT_TARGET, null)),
        imageTarget = preferredLanguage(preferences.getString(IMAGE_TARGET, null)),
    ))
    internal val state = mutable.asStateFlow()
    internal val frames = TranslationFrames()
    private val engine = ResidentInference.engine
    private val operationOwner = Any()
    @Volatile private var operationCancelled = false
    private var deferredImage: Uri? = null

    init { refresh() }

    private fun update(change: (TranslatorState) -> TranslatorState) = mutable.update(change)

    fun select(screen: Screen) = update { it.copy(screen = screen) }
    fun source(text: String) = update { it.copy(source = text) }
    fun ocrText(text: String) = update {
        if (text == it.ocrText) it else it.copy(ocrText = text, imageOutput = "", imageTranslations = emptyMap())
    }
    fun target(language: Language, image: Boolean) {
        preferences.edit().putString(if (image) IMAGE_TARGET else TEXT_TARGET, language.name).apply()
        update {
            if (!image) it.copy(textTarget = language)
            else if (language == it.imageTarget) it
            else it.copy(imageTarget = language, imageOutput = "", imageTranslations = emptyMap())
        }
    }
    fun threads(count: Int) = update { if (it.busy) it else it.copy(threads = count.coerceIn(1, 8)) }
    internal fun tuneCpu(change: (CpuTuning) -> CpuTuning) =
        update { if (it.busy) it else it.copy(cpuTuning = change(it.cpuTuning)) }
    internal fun preferBackend(preference: BackendPreference) = mutable.value.changeBackendIfIdle(preference) {
        saveBackendPreference(backendPreferences, preference)
        update { it.copy(backendPreference = preference, backendSwitching = true) }
        run("Switching backend…") {
            engine.close()
            update { it.copy(actualBackend = null) }
            if (modelFile() != null) {
                update { it.copy(status = "Loading model…") }
                load()
            }
            update { it.copy(status = "") }
        }
    }

    fun error(message: String) = update { it.copy(status = message) }

    private fun modelFile(): File? =
        File(app.filesDir, MODEL_NAME).takeIf(File::isFile)
            ?: app.getExternalFilesDir(null)?.resolve(MODEL_NAME)?.takeIf(File::isFile)

    fun refresh() = run("Checking for GGUF…") {
        val file = modelFile()
        update { it.copy(model = file?.name, actualBackend = engine.actualBackend?.format(arm64), status = "") }
    }

    fun importModel(uri: Uri) = run("Importing GGUF…") {
        val resolver = app.contentResolver
        val size = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        } ?: 0L
        val pending = File(app.filesDir, "$MODEL_NAME.partial")
        try {
            val stream = checkNotNull(resolver.openInputStream(uri)) { "Could not open the selected file." }
            DataInputStream(stream.buffered()).use { input ->
                val magic = ByteArray(4)
                input.readFully(magic)
                check(magic.decodeToString() == "GGUF") {
                    "Choose a Hy-MT3 GGUF file."
                }
                pending.outputStream().buffered().use { output ->
                    output.write(magic)
                    val buffer = ByteArray(1024 * 1024)
                    var copied = 4L
                    while (true) {
                        checkCancelled()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        update {
                            it.copy(
                                status = "Importing GGUF… ${copied / (1024 * 1024)} MiB",
                                progress = if (size > 0) (copied.toFloat() / size).coerceIn(0f, 1f) else null,
                            )
                        }
                    }
                    check(size <= 0 || copied == size) { "The imported file is incomplete." }
                }
            }
            checkCancelled()
            check(pending.renameTo(File(app.filesDir, MODEL_NAME))) { "Could not save GGUF." }
            engine.close()
            update { it.copy(model = MODEL_NAME, actualBackend = null, status = "Model imported.") }
        } finally {
            pending.delete()
        }
    }

    fun recognize(uri: Uri) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            error("Select a local image using an Android content provider.")
            return
        }
        select(Screen.Image)
        if (mutable.value.busy) {
            deferredImage = uri
            return
        }
        run("Recognizing Japanese text…") {
            recognizeBitmap(decodeOcrBitmap(app.contentResolver, uri), autoTranslate = false)
        }
    }

    internal fun recognizeCapture(bitmap: Bitmap) {
        if (mutable.value.busy) {
            bitmap.recycle()
            return
        }
        run("Recognizing Japanese text…", measureFrames = true) { recognizeBitmap(bitmap, autoTranslate = true) }
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap, autoTranslate: Boolean) {
        update { it.copy(image = OcrImage(bitmap, emptyList()), ocrText = "", imageOutput = "", imageTranslations = emptyMap()) }
        checkCancelled()
        val start = SystemClock.elapsedRealtime()
        val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        val result = try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        } finally {
            recognizer.close()
        }
        checkCancelled()
        val lines = orderOcrLines(result.textBlocks.flatMap { it.lines }.map { line ->
            val box = line.boundingBox
            val bounds = box?.let {
                ImageRect(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
            }
            val corners = line.cornerPoints.orEmpty().map { ImagePoint(it.x.toFloat(), it.y.toFloat()) }
            OcrLine(
                line.text,
                box?.left ?: corners.minOfOrNull { it.x.toInt() } ?: 0,
                box?.top ?: corners.minOfOrNull { it.y.toInt() } ?: 0,
                box?.bottom ?: corners.maxOfOrNull { it.y.toInt() } ?: 0,
                overlayRegion(bounds, corners),
            )
        })
        val recognized = OcrImage(bitmap, lines)
        val hasModel = modelFile() != null
        Log.i("JPTranslator", "OCR: wall_ms=${SystemClock.elapsedRealtime() - start} lines=${lines.size}")
        update {
            it.copy(
                image = recognized,
                ocrText = recognized.text,
                status = when {
                    recognized.text.isBlank() -> "No Japanese text found."
                    autoTranslate && !hasModel -> "OCR ready. Import the GGUF, then tap Translate."
                    autoTranslate -> "Translating captured text…"
                    else -> "OCR ready. Translate for the overlay, or edit the text for plain translation."
                },
            )
        }
        if (autoTranslate && hasModel && recognized.text.isNotBlank()) {
            val input = mutable.value
            translateLines(lines, input.imageTarget, input.threads, input.cpuTuning, viewport = null)
        }
    }

    internal fun translate(image: Boolean, viewport: ImageRect? = null) {
        val input = mutable.value
        run("Loading model…", measureFrames = true) {
            if (image && input.hasLineText) {
                translateLines(checkNotNull(input.image).lines, input.imageTarget, input.threads, input.cpuTuning, viewport)
                return@run
            }
            val request = if (image) TranslationRequest(input.ocrText, input.imageTarget)
            else textRequest(input.source, input.textTarget)
            val chunks = translationChunks(request.text)
            check(chunks.isNotEmpty()) { "Enter text to translate." }
            fun display(text: String) = update {
                if (image) it.copy(imageOutput = text) else it.copy(output = text)
            }
            display("")
            load()
            val finished = mutableListOf<String>()
            val throttle = UpdateThrottle()
            var limited = false
            for ((index, chunk) in chunks.withIndex()) {
                checkCancelled()
                update { it.copy(status = "Translating ${index + 1} of ${chunks.size}…") }
                val streamed = ByteArrayOutputStream()
                val stats = engine.translate(request.prompt(chunk), input.threads, tuning = input.cpuTuning,
                    onCpuFallback = ::showCpuFallback) { bytes ->
                    streamed.write(bytes)
                    if (throttle.ready(SystemClock.elapsedRealtime())) {
                        display((finished + streamed.toString(Charsets.UTF_8.name()).trimEnd('\uFFFD')).joinToString("\n\n"))
                    }
                }
                limited = limited || stats.hitLimit
                finished.add(streamed.toString(Charsets.UTF_8.name()).trim())
                display(finished.joinToString("\n\n"))
            }
            update { it.copy(status = if (limited) "Output limit reached; some text may be missing." else "Done.") }
        }
    }

    private fun translateLines(lines: List<OcrLine>, target: Language, threads: Int, tuning: CpuTuning, viewport: ImageRect?) {
        val start = SystemClock.elapsedRealtime()
        val plan = imageBatchPlan(lines, viewport)
        val total = plan.originals.size
        val completed = sortedMapOf<Int, String>()
        val loadsBefore = engine.completedLoads
        var loadMs = 0.0
        var prefillTokens = 0
        var decodeTokens = 0
        var reusedTokens = 0
        var prefillMs = 0.0
        var decodeMs = 0.0
        var contextMs = 0.0
        val throttle = UpdateThrottle()
        fun display() = update {
            it.copy(
                imageOutput = completed.values.joinToString("\n"),
                imageTranslations = completed.toMap(),
                progress = completed.size.toFloat() / total,
                status = "Translating: ${completed.size} / $total lines",
            )
        }
        update { it.copy(imageOutput = "", imageTranslations = emptyMap(), progress = 0f) }
        var ready = false
        fun ensureLoaded() {
            if (ready) return
            if (engine.actualBackend == null) update { it.copy(status = "Loading model…") }
            load()
            ready = true
        }
        val result = runImageBatches(
            plan, target, ::checkCancelled,
            fits = { prompt -> ensureLoaded(); engine.promptFits(prompt) },
            translate = { prompt, sink ->
                ensureLoaded()
                val stats = engine.translate(prompt.body, threads, prompt.cap, prompt.prefix, tuning,
                    onCpuFallback = ::showCpuFallback) { sink(it) }
                checkCancelled()
                loadMs = stats.loadMs
                prefillTokens += stats.prefillTokens
                decodeTokens += stats.decodeTokens
                reusedTokens += stats.reusedTokens
                prefillMs += stats.prefillMs
                decodeMs += stats.decodeMs
                contextMs += stats.contextMs
                stats.hitLimit
            },
            publish = { index, text ->
                completed[index] = text
                if (throttle.ready(SystemClock.elapsedRealtime())) display()
            },
        )
        display()
        val elapsed = SystemClock.elapsedRealtime() - start
        val loads = engine.completedLoads - loadsBefore
        Log.i("JPTranslator", "Image: wall_ms=$elapsed lines=$total loads=$loads load_ms=${if (loads == 0) 0.0 else loadMs}" +
            " prefill_tokens=$prefillTokens prefill_ms=$prefillMs decode_tokens=$decodeTokens decode_ms=$decodeMs" +
            " reused_tokens=$reusedTokens requests=${result.initialRequests + result.fallbackRequests}" +
            " primary_requests=${result.initialRequests} retries=${result.fallbackRequests} fallback_rows=${result.fallbackRows}" +
            " kept_original_chunks=${result.keptOriginal} context_ms=$contextMs ${if (ready) engine.settingsUsed else ""}")
        val duration = String.format(Locale.US, "%.2f s", elapsed / 1000.0)
        update {
            val warning = if (result.keptOriginal > 0) " Some unverified text was kept in Japanese."
                else if (result.limited) " Output limit reached." else ""
            it.copy(status = "$total / $total lines in $duration.$warning")
        }
    }

    fun benchmark(reload: Boolean = false) {
        val input = mutable.value
        run("Preparing model for benchmark…", measureFrames = true) {
            update { it.copy(benchmark = "") }
            val before = engine.completedLoads
            if (reload) engine.close()
            load()
            update { it.copy(status = "Running Japanese → English benchmark…") }
            val output = ByteArrayOutputStream()
            val power = app.getSystemService(PowerManager::class.java)
            val thermalBefore = power.currentThermalStatus
            val stats = engine.translate(TranslationRequest(BENCHMARK_TEXT, Language.English).prompt(BENCHMARK_TEXT),
                input.threads, tuning = input.cpuTuning, greedy = true, onCpuFallback = ::showCpuFallback) {
                output.write(it)
            }
            val backend = checkNotNull(engine.actualBackend).format(arm64)
            val thermalAfter = power.currentThermalStatus
            val priority = Process.getThreadPriority(Process.myTid())
            val settingsUsed = engine.settingsUsed
            Log.i("JPTranslator", "Benchmark: backend=$backend $settingsUsed load_ms=${stats.loadMs}" +
                " reloaded=${engine.completedLoads != before} context_ms=${stats.contextMs}" +
                " prefill_tokens=${stats.prefillTokens} prefill_ms=${stats.prefillMs}" +
                " decode_tokens=${stats.decodeTokens} decode_ms=${stats.decodeMs} first_token_ms=${stats.firstTokenMs}" +
                " reused_tokens=${stats.reusedTokens} thermal=$thermalBefore->$thermalAfter worker_nice=$priority sampler=greedy")
            val result = buildString {
                appendLine("Device: ${Build.MODEL}")
                appendLine("Backend: $backend")
                if (!arm64) appendLine("x86_64 functional-only; not representative of the vivo phone.")
                val cpu = input.cpuTuning
                appendLine("Requested CPU: ${input.threads} decode / ${cpu.batchThreads} prefill threads; " +
                    "microbatch ${cpu.microbatch}; ${if (cpu.residentPool) "resident" else "default"} pool; " +
                    "${if (cpu.bigCores) "big cores" else "system affinity"}; Flash ${if (cpu.flashAuto) "Auto" else "Off"}")
                appendLine("Used: $settingsUsed")
                val loadLabel = if (engine.completedLoads == before) "Last model load (already resident)" else "Model load"
                appendLine(String.format(Locale.US, "$loadLabel: %.1f ms", stats.loadMs))
                appendLine(engine.loadProfile)
                appendLine(String.format(Locale.US, "Context setup: %.1f ms", stats.contextMs))
                appendLine(String.format(Locale.US, "First token (after model load): %.1f ms", stats.firstTokenMs))
                appendLine(String.format(Locale.US, "Prefill: %.2f tokens/s", stats.prefillRate))
                appendLine(String.format(Locale.US, "Decode: %.2f tokens/s", stats.decodeRate))
                appendLine("Tokens: ${stats.prefillTokens} prefill, ${stats.decodeTokens} decode, ${stats.reusedTokens} reused (greedy)")
                appendLine("Thermal status: $thermalBefore → $thermalAfter; worker nice: $priority")
                append("Translation: ${output.toString(Charsets.UTF_8.name()).trim()}")
            }
            update { it.copy(benchmark = result, status = "Benchmark complete.") }
        }
    }

    private fun load(): BackendStatus {
        val file = checkNotNull(modelFile()) { "No GGUF found. Import the model or use adb push." }
        val settings = mutable.value
        return try {
            engine.load(file.absolutePath, settings.backendPreference, settings.threads)
        } finally {
            update { it.copy(actualBackend = engine.actualBackend?.format(arm64)) }
        }
    }

    private fun showCpuFallback(status: BackendStatus.Cpu) {
        update { it.copy(actualBackend = status.format(arm64)) }
    }

    private fun checkCancelled() {
        if (operationCancelled) throw CancellationException("Cancelled.")
    }

    fun cancel() {
        operationCancelled = true
        ResidentInference.cancel(operationOwner)
        update { it.copy(status = "Cancelling…") }
    }

    private fun run(message: String, measureFrames: Boolean = false, action: suspend () -> Unit) {
        if (mutable.value.busy) return
        operationCancelled = false
        update { it.copy(busy = true, status = message, progress = null, lastFrames = if (measureFrames) null else it.lastFrames) }
        if (measureFrames) frames.begin(System.nanoTime())
        viewModelScope.launch {
            try {
                withContext(ResidentInference.worker) {
                    ResidentInference.operations.withLock {
                        ResidentInference.begin(operationOwner) { operationCancelled }
                        try {
                            checkCancelled()
                            action()
                        } finally {
                            ResidentInference.end()
                            update { it.copy(actualBackend = engine.actualBackend?.format(arm64)) }
                        }
                    }
                }
            } catch (failure: Exception) {
                error(if (operationCancelled) "Cancelled." else failure.localizedMessage ?: "Operation failed.")
            } finally {
                val frameResult = if (measureFrames) frames.finish() else null
                if (frameResult != null) {
                    Log.i("JPTranslator", "Frames: total=${frameResult.frames} janky=${frameResult.janky} reports_dropped=${frameResult.reportsDropped}")
                }
                update {
                    it.copy(busy = false, progress = null, backendSwitching = false,
                        lastFrames = frameResult ?: it.lastFrames)
                }
                if (viewModelScope.isActive) {
                    deferredImage?.let {
                        deferredImage = null
                        recognize(it)
                    }
                }
            }
        }
    }

    override fun onCleared() {
        deferredImage = null
        operationCancelled = true
        ResidentInference.cancel(operationOwner)
    }
}
