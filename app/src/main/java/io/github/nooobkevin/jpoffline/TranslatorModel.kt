package io.github.nooobkevin.jpoffline

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

private const val MODEL_NAME = "Hy-MT3-1.8B-Q4_K_M.gguf"
private const val BENCHMARK_TEXT = "すみません、駅はどこですか？"
private const val PREFER_GPU = "prefer_gpu"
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
    val backendPreference: BackendPreference = BackendPreference.CPU,
    val actualBackend: String? = null,
    val textTarget: Language = Language.Japanese,
    val imageTarget: Language = Language.English,
    val threads: Int = 4,
) {
    val hasLineText get() = image?.text == ocrText && ocrText.isNotBlank()
}

class TranslatorModel(private val app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("inference", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(TranslatorState(
        backendPreference = if (preferences.getBoolean(PREFER_GPU, false)) BackendPreference.GPU else BackendPreference.CPU,
    ))
    internal val state = mutable.asStateFlow()
    private val executor = Executors.newSingleThreadExecutor()
    private val worker = executor.asCoroutineDispatcher()
    private val engine = NativeEngine()
    private var deferredImage: Uri? = null

    init { refresh() }

    private fun update(change: (TranslatorState) -> TranslatorState) = mutable.update(change)

    fun select(screen: Screen) = update { it.copy(screen = screen) }
    fun source(text: String) = update { it.copy(source = text) }
    fun ocrText(text: String) = update {
        if (text == it.ocrText) it else it.copy(ocrText = text, imageOutput = "", imageTranslations = emptyMap())
    }
    fun target(language: Language, image: Boolean) = update {
        if (image) {
            if (language == it.imageTarget) it
            else it.copy(imageTarget = language, imageOutput = "", imageTranslations = emptyMap())
        } else it.copy(textTarget = language)
    }
    fun threads(count: Int) = update { it.copy(threads = count.coerceIn(1, 8)) }
    internal fun preferBackend(preference: BackendPreference) {
        if (mutable.value.busy) return
        preferences.edit().putBoolean(PREFER_GPU, preference == BackendPreference.GPU).apply()
        update { it.copy(backendPreference = preference) }
    }

    fun error(message: String) = update { it.copy(status = message) }

    private fun modelFile(): File? =
        File(app.filesDir, MODEL_NAME).takeIf(File::isFile)
            ?: app.getExternalFilesDir(null)?.resolve(MODEL_NAME)?.takeIf(File::isFile)

    fun refresh() = run("Checking for GGUF…") {
        val file = modelFile()
        update { it.copy(model = file?.name, status = "") }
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
            update { it.copy(image = null, ocrText = "", imageOutput = "", imageTranslations = emptyMap()) }
            val bitmap = decodeOcrBitmap(app.contentResolver, uri)
            checkCancelled()
            update { it.copy(image = OcrImage(bitmap, emptyList())) }
            val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            try {
                val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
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
                update {
                    it.copy(
                        image = recognized,
                        ocrText = recognized.text,
                        status = if (recognized.text.isEmpty()) "No Japanese text found."
                        else "OCR ready. Translate for the overlay, or edit the text for plain translation.",
                    )
                }
            } finally {
                recognizer.close()
            }
        }
    }

    fun translate(image: Boolean) {
        val input = mutable.value
        run("Loading model…") {
            if (image && input.hasLineText) {
                translateLines(checkNotNull(input.image).lines, input.imageTarget, input.threads)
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
            var limited = false
            for ((index, chunk) in chunks.withIndex()) {
                checkCancelled()
                update { it.copy(status = "Translating ${index + 1} of ${chunks.size}…") }
                val streamed = ByteArrayOutputStream()
                val stats = engine.translate(request.prompt(chunk), input.threads) { bytes ->
                    streamed.write(bytes)
                    display((finished + streamed.toString(Charsets.UTF_8.name()).trimEnd('\uFFFD')).joinToString("\n\n"))
                }
                limited = limited || stats[3] != 0.0
                finished.add(streamed.toString(Charsets.UTF_8.name()).trim())
                display(finished.joinToString("\n\n"))
            }
            update { it.copy(status = if (limited) "Output limit reached; some text may be missing." else "Done.") }
        }
    }

    private fun translateLines(lines: List<OcrLine>, target: Language, threads: Int) {
        val jobs = planImageTranslation(lines, target, withContext = true).toList()
        val total = jobs.size
        val completed = mutableListOf<String>()
        var limited = false
        update { it.copy(imageOutput = "", imageTranslations = emptyMap(), progress = 0f) }
        if (jobs.any { it.prompts.isNotEmpty() }) {
            update { it.copy(status = "Loading model… 0 / $total lines") }
            load()
        }
        fun translateLine(prompt: String): Pair<String, Boolean> {
            checkCancelled()
            val bytes = ByteArrayOutputStream()
            val stats = engine.translate(prompt, threads) { bytes.write(it) }
            checkCancelled()
            return bytes.toString(Charsets.UTF_8.name()).trim() to (stats[3] != 0.0)
        }
        for (job in jobs) {
            checkCancelled()
            update { it.copy(status = "Translating: ${completed.size} / $total lines") }
            val output = if (job.prompts.isEmpty()) job.original else job.prompts.indices.joinToString("\n") { part ->
                val (first, hitLimit) = translateLine(job.prompts[part])
                val (text, truncated) = if (job.needsRetry(part, first, hitLimit)) {
                    translateLine(job.isolatedPrompts[part])
                } else first to hitLimit
                limited = limited || truncated
                text
            }.trim()
            val display = output.ifEmpty { "[Translation unavailable]" }
            completed += display
            update {
                it.copy(
                    imageOutput = completed.joinToString("\n"),
                    imageTranslations = it.imageTranslations + (job.index to display),
                    progress = completed.size.toFloat() / total,
                    status = "Translating: ${completed.size} / $total lines",
                )
            }
        }
        update {
            it.copy(status = if (limited) "$total / $total lines. Output limit reached; some text may be missing."
            else "Done. $total / $total lines.")
        }
    }

    fun benchmark() {
        val threads = mutable.value.threads
        run("Reloading model for benchmark…") {
            update { it.copy(benchmark = "") }
            val backend = load(reload = true).format(arm64)
            update { it.copy(status = "Running Japanese → English benchmark…") }
            val output = ByteArrayOutputStream()
            val stats = engine.translate(TranslationRequest(BENCHMARK_TEXT, Language.English).prompt(BENCHMARK_TEXT), threads) {
                output.write(it)
            }
            val result = buildString {
                appendLine("Device: ${Build.MODEL}")
                appendLine("Backend: $backend")
                if (!arm64) appendLine("x86_64 functional-only; not representative of the vivo phone.")
                appendLine("Threads: $threads")
                appendLine(String.format(Locale.US, "Model load: %.1f ms", stats[0]))
                appendLine(String.format(Locale.US, "Prefill: %.2f tokens/s", stats[1]))
                appendLine(String.format(Locale.US, "Decode: %.2f tokens/s", stats[2]))
                append("Translation: ${output.toString(Charsets.UTF_8.name()).trim()}")
            }
            update { it.copy(benchmark = result, status = "Benchmark complete.") }
        }
    }

    private fun load(reload: Boolean = false): BackendStatus {
        val file = checkNotNull(modelFile()) { "No GGUF found. Import the model or use adb push." }
        val settings = mutable.value
        return try {
            engine.load(file.absolutePath, settings.backendPreference, settings.threads, reload)
        } finally {
            update { it.copy(actualBackend = engine.actualBackend?.format(arm64)) }
        }
    }

    private fun checkCancelled() {
        if (engine.isCancelled()) throw CancellationException("Cancelled.")
    }

    fun cancel() {
        engine.cancel(true)
        update { it.copy(status = "Cancelling…") }
    }

    private fun run(message: String, action: suspend () -> Unit) {
        if (mutable.value.busy) return
        engine.cancel(false)
        update { it.copy(busy = true, status = message, progress = null) }
        viewModelScope.launch {
            try {
                withContext(worker) { action() }
            } catch (failure: Exception) {
                error(if (engine.isCancelled()) "Cancelled." else failure.localizedMessage ?: "Operation failed.")
            } finally {
                update { it.copy(busy = false, progress = null) }
                deferredImage?.let {
                    deferredImage = null
                    recognize(it)
                }
            }
        }
    }

    override fun onCleared() {
        deferredImage = null
        engine.cancel(true)
        executor.execute {
            engine.close()
            worker.close()
        }
    }
}
