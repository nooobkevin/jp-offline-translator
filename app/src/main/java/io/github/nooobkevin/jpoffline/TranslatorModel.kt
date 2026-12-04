package io.github.nooobkevin.jpoffline

import android.app.ActivityManager
import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.Trace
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
    val backendPreference: BackendPreference = DEFAULT_BACKEND,
    val actualBackend: String? = null,
    val backendSwitching: Boolean = false,
    val metricsOptions: MetricsOptions = MetricsOptions(),
    val lastMetrics: RunMetrics? = null,
    val comparison: ComparisonResult? = null,
    val fullDeviceTest: FullDeviceTestResult? = null,
    val restoringComparison: Boolean = false,
    val textTarget: Language = preferredLanguage(null),
    val imageTarget: Language = preferredLanguage(null),
    val threads: Int = 4,
    val cpuTuning: CpuTuning = CpuTuning(),
) {
    val hasLineText get() = image?.text == ocrText && ocrText.isNotBlank()
    val backendPickerEnabled get() = !busy && !backendSwitching
    val visibleMetrics get() = lastMetrics.takeIf { metricsOptions.enabled }
    val runConfig get() = RunConfig(backendPreference, threads, cpuTuning)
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
        metricsOptions = MetricsOptions(
            enabled = preferences.getBoolean(METRICS_PREF, false),
            detailed = preferences.getBoolean(DETAILED_METRICS_PREF, false),
        ),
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

    fun enableMetrics(enabled: Boolean) {
        if (mutable.value.busy) return
        preferences.edit().putBoolean(METRICS_PREF, enabled).apply()
        update { it.copy(metricsOptions = it.metricsOptions.copy(enabled = enabled)) }
    }

    fun enableDetailedMetrics(enabled: Boolean) {
        if (mutable.value.busy) return
        preferences.edit().putBoolean(DETAILED_METRICS_PREF, enabled).apply()
        update { it.copy(metricsOptions = it.metricsOptions.copy(detailed = enabled)) }
    }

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

    private fun repackDirectory() = File(app.filesDir, "packed-weights-v1")

    fun clearRepackCache() = run("Clearing repack cache…") {
        engine.close()
        val directory = repackDirectory()
        check(clearPackedWeights(directory)) { "Could not clear the repack cache." }
        update { it.copy(lastMetrics = null, status = "Repack cache cleared. The next CPU repack-On load is a first open.") }
    }

    private fun imageTerms(target: Language): List<GlossaryMatch> {
        val name = "image-terms.tsv"
        val file = File(app.filesDir, name).takeIf(File::isFile)
            ?: app.getExternalFilesDir(null)?.resolve(name)?.takeIf(File::isFile)
            ?: return emptyList()
        return runCatching {
            file.bufferedReader().use { reader ->
                val chars = CharArray(8193)
                var used = 0
                while (used < chars.size) {
                    val count = reader.read(chars, used, chars.size - used)
                    if (count < 0) break
                    used += count
                }
                if (used == chars.size) emptyList() else imageTerminology(String(chars, 0, used), target)
            }
        }.getOrDefault(emptyList())
    }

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
        run("Recognizing Japanese text…") { recognizeBitmap(bitmap, autoTranslate = true) }
    }

    private suspend fun readImageLines(
        bitmap: Bitmap,
        onSubmitted: () -> Unit = {},
        onOcrMs: ((Double) -> Unit)? = null,
    ): List<OcrLine> {
        checkCancelled()
        val start = SystemClock.elapsedRealtimeNanos()
        val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        val completedAt = if (onOcrMs == null) null else java.util.concurrent.atomic.AtomicLong()
        val result = try {
            val task = recognizer.process(InputImage.fromBitmap(bitmap, 0))
            if (completedAt != null) {
                task.addOnCompleteListener({ it.run() }) { completedAt.set(SystemClock.elapsedRealtimeNanos()) }
            }
            onSubmitted()
            task.await()
        } finally {
            recognizer.close()
        }
        onOcrMs?.invoke(((completedAt?.get()?.takeIf { it > 0 } ?: SystemClock.elapsedRealtimeNanos()) - start) / 1e6)
        checkCancelled()
        val rawLines = result.textBlocks.flatMapIndexed { block, recognizedBlock -> recognizedBlock.lines.map { line ->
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
                block,
            )
        } }
        return layoutOcr(rawLines, bitmap.imageSize).map(OcrUnit::line)
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap, autoTranslate: Boolean) {
        update { it.copy(image = OcrImage(bitmap, emptyList()), ocrText = "", imageOutput = "", imageTranslations = emptyMap()) }
        val start = SystemClock.elapsedRealtime()
        val lines = readImageLines(bitmap)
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
            measureRun(Screen.Image, input.runConfig, input.metricsOptions) { metrics ->
                translateLines(lines, input.imageTarget, input.runConfig, viewport = null, metrics = metrics)
                RunOutcome.OK
            }
        }
    }

    internal fun translate(image: Boolean, viewport: ImageRect? = null) {
        val input = mutable.value
        val config = input.runConfig
        run("Loading model…") {
            measureRun(if (image) Screen.Image else Screen.Text, config, input.metricsOptions) { metrics ->
                if (image && input.hasLineText) {
                    translateLines(checkNotNull(input.image).lines, input.imageTarget, config, viewport, metrics)
                    RunOutcome.OK
                } else {
                    translateText(input, config, image, metrics)
                }
            }
        }
    }

    private fun translateText(input: TranslatorState, config: RunConfig, image: Boolean, metrics: MetricsCollector?): RunOutcome {
        val request = if (image) TranslationRequest(input.ocrText, input.imageTarget)
            else textRequest(input.source, input.textTarget)
        val chunks = translationChunks(request.text)
        check(chunks.isNotEmpty()) { "Enter text to translate." }
        fun display(text: String) = update {
            if (image) it.copy(imageOutput = text) else it.copy(output = text)
        }
        display("")
        load(config)
        val finished = mutableListOf<String>()
        val throttle = UpdateThrottle()
        var limited = false
        for ((index, chunk) in chunks.withIndex()) {
            checkCancelled()
            update { it.copy(status = "Translating ${index + 1} of ${chunks.size}…") }
            val streamed = ByteArrayOutputStream()
            val stats = engine.translate(request.prompt(chunk), config.threads, tuning = config.tuning,
                detailed = metrics?.detailed == true, onCpuFallback = ::showCpuFallback) { bytes ->
                streamed.write(bytes)
                if (throttle.ready(SystemClock.elapsedRealtime())) {
                    display((finished + streamed.toString(Charsets.UTF_8.name()).trimEnd('\uFFFD')).joinToString("\n\n"))
                }
            }
            metrics?.add(stats)
            limited = limited || stats.hitLimit
            finished.add(streamed.toString(Charsets.UTF_8.name()).trim())
            display(finished.joinToString("\n\n"))
        }
        if (image && metrics != null) {
            metrics.image = ImageCounts(finished.sumOf { text -> text.lineSequence().count(String::isNotBlank) },
                chunks.size, 0, 0, request.text.lineSequence().count(String::isNotBlank))
        }
        update { it.copy(status = if (limited) "Output limit reached; some text may be missing." else "Done.") }
        return if (finished.any(String::isNotBlank)) RunOutcome.OK else RunOutcome.EMPTY
    }

    private fun translateLines(
        lines: List<OcrLine>, target: Language, config: RunConfig, viewport: ImageRect?, metrics: MetricsCollector?,
        sweep: Boolean = false, cacheDirectory: File = repackDirectory(),
    ) {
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
                progress = if (sweep) it.progress else completed.size.toFloat() / total,
                status = if (sweep) it.status else "Translating: ${completed.size} / $total lines",
            )
        }
        update { it.copy(imageOutput = "", imageTranslations = emptyMap(), progress = if (sweep) it.progress else 0f) }
        var ready = false
        fun ensureLoaded() {
            if (ready) return
            if (!sweep && engine.actualBackend == null) update { it.copy(status = "Loading model…") }
            load(config, cacheDirectory)
            ready = true
        }
        fun translate(prompt: ImagePrompt, sink: (ByteArray) -> Unit): Boolean {
            ensureLoaded()
            val stats = engine.translate(prompt.body, config.threads, prompt.cap, prompt.prefix, config.tuning,
                detailed = metrics?.detailed == true, warmMode = config.warmMode, onCpuFallback = ::showCpuFallback) { sink(it) }
            checkCancelled()
            metrics?.add(stats)
            loadMs = stats.loadMs
            prefillTokens += stats.prefillTokens
            decodeTokens += stats.decodeTokens
            reusedTokens += stats.reusedTokens
            prefillMs += stats.prefillMs
            decodeMs += stats.decodeMs
            contextMs += stats.contextMs
            return stats.hitLimit
        }
        val variant = config.imageInference
        var firstGroup = true
        val independent: ((List<ImagePrompt>, (Int, String, Boolean) -> Unit) -> Unit)? =
            if (variant == ImageInference.PAGE) null else { prompts, publish ->
                ensureLoaded()
                if (variant.parallel) {
                    if (firstGroup && variant.runsOcr) metrics?.markFirstTokenOffset(SystemClock.elapsedRealtimeNanos())
                    firstGroup = false
                    val stats = engine.translateLines(prompts, config) { index, bytes, limited ->
                        checkCancelled()
                        publish(index, bytes.decodeToString(), limited)
                    }
                    metrics?.add(stats)
                } else {
                    prompts.forEachIndexed { index, prompt ->
                        val output = ByteArrayOutputStream()
                        val limited = translate(prompt, output::write)
                        publish(index, output.toString(Charsets.UTF_8.name()), limited)
                    }
                }
            }
        val result = runImageBatches(
            plan, target, ::checkCancelled,
            customTerms = imageTerms(target),
            fits = { prompt -> ensureLoaded(); engine.promptFits(prompt) },
            translate = ::translate,
            independent = independent,
            independentWidth = variant.width,
            independentCopyPrefix = variant.copyPrefix,
            publish = { index, text ->
                completed[index] = text
                if (throttle.ready(SystemClock.elapsedRealtime())) display()
            },
        )
        metrics?.image = ImageCounts(completed.size, result.initialRequests + result.fallbackRequests,
            result.fallbackRows, result.keptOriginal, plan.parts.keys.sumOf { lines[it].sourceRows })
        display()
        if (sweep) return
        val elapsed = SystemClock.elapsedRealtime() - start
        val loads = engine.completedLoads - loadsBefore
        Log.i("JPTranslator", "Image: wall_ms=$elapsed lines=$total loads=$loads load_ms=${if (loads == 0) 0.0 else loadMs}" +
            " prefill_tokens=$prefillTokens prefill_ms=$prefillMs decode_tokens=$decodeTokens decode_ms=$decodeMs" +
            " reused_tokens=$reusedTokens requests=${result.initialRequests + result.fallbackRequests}" +
            " primary_requests=${result.initialRequests} retries=${result.fallbackRequests} fallback_rows=${result.fallbackRows}" +
            " kept_original_chunks=${result.keptOriginal} context_ms=$contextMs ${if (ready) engine.settingsUsed(variant.parallel) else ""}")
        val duration = String.format(Locale.US, "%.2f s", elapsed / 1000.0)
        update {
            val warning = if (result.keptOriginal > 0) " Some unverified text was kept in Japanese."
                else if (result.limited) " Output limit reached." else ""
            it.copy(status = "$total / $total lines in $duration.$warning")
        }
    }

    fun benchmark(reload: Boolean = false) {
        val input = mutable.value
        run("Running Japanese → English benchmark…") {
            val (outcome) = measureRun(Screen.Benchmark, input.runConfig, input.metricsOptions, reload = reload) { metrics ->
                benchmarkOnce(input.runConfig, metrics, log = true)
            }
            update { it.copy(status = if (outcome == RunOutcome.OK) "Benchmark complete." else "Benchmark output was empty.") }
        }
    }

    fun runComparison() {
        val input = mutable.value
        run("Preparing comparison…") {
            check(modelFile() != null) { "Import the GGUF before running the comparison." }
            val plan = comparisonPlan()
            val rows = mutableListOf<ComparisonRow>()
            val device = DeviceInfo(Build.MANUFACTURER, Build.MODEL)
            var restored = false
            update { it.copy(comparison = null) }
            try {
                runComparisonPlan(plan, ::checkCancelled, perform = { step ->
                    update { it.copy(status = "${rows.size + 1}/${plan.size} · ${step.label}",
                        progress = rows.size.toFloat() / plan.size) }
                    val (_, metrics) = measureRun(Screen.Benchmark, step.config, input.metricsOptions,
                        comparison = true, reload = step.trial == BenchmarkTrial.COLD) { collector ->
                        comparisonAttempt(onFailure = {
                            checkCancelled()
                            RunOutcome.ERROR
                        }) {
                            benchmarkOnce(step.config, collector, log = false)
                        }
                    }
                    rows += ComparisonRow(device, step, checkNotNull(metrics))
                    update { it.copy(comparison = ComparisonResult(rows.toList(), input.metricsOptions.detailed)) }
                }, restore = {
                    update { it.copy(restoringComparison = true, status = "Restoring your backend…", progress = null) }
                    ResidentInference.prepareRestore(operationOwner)
                    engine.close()
                    restored = comparisonAttempt(onFailure = { false }) {
                        if (modelFile() != null) load(input.runConfig)
                        true
                    }
                })
            } catch (_: CancellationException) {
                update { it.copy(status = if (restored) "Comparison cancelled; backend restored."
                    else "Comparison cancelled; could not restore the backend.") }
                return@run
            }
            val result = if (operationCancelled) "Comparison cancelled" else "Comparison complete (${rows.size} runs)"
            update { it.copy(status = if (restored) "$result; backend restored." else "$result; could not restore the backend.") }
        }
    }

    fun runFullTest() {
        val input = mutable.value
        if (input.busy) return
        val photo = input.image
        val plan = prepareFullDeviceTest(photo != null, photo?.lines?.any { it.text.isNotBlank() } == true, input.runConfig)
            .getOrElse { return error(checkNotNull(it.message)) }
        val photoLines = checkNotNull(photo).lines
        run("Preparing full test…") {
            check(modelFile() != null) { "Import the GGUF before running the full test." }
            val testCache = kotlin.io.path.createTempDirectory(app.cacheDir.toPath(), "full-test-weights-").toFile()
            val rows = mutableListOf<FullDeviceTestRow>()
            var restored = false
            update { it.copy(fullDeviceTest = null) }
            try {
                runFullDeviceTest(plan, DeviceTestSettings(input.runConfig, input.metricsOptions), ::checkCancelled,
                    applySettings = { settings ->
                        update { it.copy(backendPreference = settings.config.backend, threads = settings.config.threads,
                            cpuTuning = settings.config.tuning, metricsOptions = settings.metrics) }
                    },
                    perform = { step, options ->
                        update { it.copy(status = "${step.index}/${plan.size} · ${step.label}",
                            progress = (step.index - 1).toFloat() / plan.size) }
                        if (step.cacheTrial == DeviceTestCacheTrial.OPEN) {
                            engine.close()
                            check(clearPackedWeights(testCache)) { "Could not reset the full-test repack cache." }
                        }
                        val (_, metrics) = measureRun(step.scope.screen, step.config, options,
                            comparison = true, reload = step.reload) { collector ->
                            comparisonAttempt(onFailure = {
                                checkCancelled()
                                RunOutcome.ERROR
                            }) {
                                step.cacheTrial?.let { load(step.config, testCache, it.overlap) }
                                when (step.scope) {
                                    DeviceTestScope.IMAGE -> {
                                        val variant = step.config.imageInference
                                        val lines = if (variant.runsOcr) {
                                            val prepare = {
                                                engine.prepareLines(imageLinePrefix(input.imageTarget), step.config)
                                            }
                                            load(step.config, testCache)
                                            readImageLines(checkNotNull(photo).bitmap, onSubmitted = {
                                                if (variant == ImageInference.LINE_OCR_OVERLAP) prepare()
                                            }, onOcrMs = { collector?.ocrMs = it }).also {
                                                if (variant == ImageInference.LINE_OCR_SERIAL) prepare()
                                            }
                                        } else photoLines
                                        translateLines(lines, input.imageTarget,
                                            step.config, viewport = null, metrics = collector, sweep = true,
                                            cacheDirectory = testCache)
                                        if ((collector?.image?.lines ?: 0) > 0) RunOutcome.OK else RunOutcome.EMPTY
                                    }
                                    DeviceTestScope.BENCHMARK -> benchmarkOnce(step.config, collector, log = false,
                                        cacheDirectory = testCache)
                                }
                            }
                        }
                        rows += FullDeviceTestRow(step, checkNotNull(metrics))
                    },
                    restoreBackend = { config ->
                        update { it.copy(restoringComparison = true, status = "Restoring your backend…", progress = null,
                            imageOutput = input.imageOutput, imageTranslations = input.imageTranslations) }
                        ResidentInference.prepareRestore(operationOwner)
                        engine.discardLines()
                        engine.close()
                        restored = comparisonAttempt(onFailure = { false }) {
                            if (modelFile() != null) load(config)
                            true
                        }
                    },
                )
            } catch (_: CancellationException) {
                update { it.copy(status = if (restored) "Full test cancelled; backend restored."
                    else "Full test cancelled; could not restore the backend.") }
                return@run
            } finally {
                testCache.deleteRecursively()
            }
            if (operationCancelled) {
                update { it.copy(status = if (restored) "Full test cancelled; backend restored."
                    else "Full test cancelled; could not restore the backend.") }
            } else {
                val result = FullDeviceTestResult(DeviceInfo(Build.MANUFACTURER, Build.MODEL), rows.toList())
                update { it.copy(fullDeviceTest = result, status = if (restored) "Full test complete (${rows.size} runs)."
                    else "Full test complete (${rows.size} runs); could not restore the backend.") }
            }
        }
    }

    private fun benchmarkOnce(
        config: RunConfig, metrics: MetricsCollector?, log: Boolean, cacheDirectory: File = repackDirectory(),
    ): RunOutcome {
        val before = engine.completedLoads
        load(config, cacheDirectory)
        val output = ByteArrayOutputStream()
        val stats = engine.translate(TranslationRequest(BENCHMARK_TEXT, Language.English).prompt(BENCHMARK_TEXT),
            config.threads, tuning = config.tuning, greedy = true, detailed = metrics?.detailed == true,
            onCpuFallback = ::showCpuFallback) { output.write(it) }
        checkCancelled()
        metrics?.add(stats)
        if (log) {
            Log.i("JPTranslator", "Benchmark: backend=${engine.actualBackend?.format(arm64)} ${engine.settingsUsed()}" +
                " load_ms=${stats.loadMs} reloaded=${engine.completedLoads != before} context_ms=${stats.contextMs}" +
                " prefill_tokens=${stats.prefillTokens} prefill_ms=${stats.prefillMs}" +
                " decode_tokens=${stats.decodeTokens} decode_ms=${stats.decodeMs} first_token_ms=${stats.firstTokenMs}" +
                " reused_tokens=${stats.reusedTokens} worker_nice=${Process.getThreadPriority(Process.myTid())} sampler=greedy")
        }
        return if (output.toString(Charsets.UTF_8.name()).isBlank()) RunOutcome.EMPTY else RunOutcome.OK
    }

    private suspend fun measureRun(
        screen: Screen,
        config: RunConfig,
        options: MetricsOptions,
        comparison: Boolean = false,
        reload: Boolean = false,
        action: suspend (MetricsCollector?) -> RunOutcome,
    ): Pair<RunOutcome, RunMetrics?> {
        val collector = if (options.enabled || comparison) MetricsCollector(options.detailed) else null
        val detailed = collector?.detailed == true
        val power = if (detailed) app.getSystemService(PowerManager::class.java) else null
        val thermalBefore = runCatching { power?.currentThermalStatus }.getOrNull()
        val loadsBefore = engine.completedLoads
        val resident = !reload && (collector == null || modelFile()?.let { engine.isResident(it.absolutePath, config) } == true)
        val start = SystemClock.elapsedRealtimeNanos()
        collector?.startNs = start
        frames.begin(System.nanoTime())
        val frameResult: TranslationFrameResult
        val trace = "JPTranslator ${screen.label}"
        if (detailed) {
            Trace.beginAsyncSection(trace, 0)
        }
        val outcome = try {
            if (reload) {
                engine.close()
            }
            action(collector).also { checkCancelled() }
        } finally {
            if (detailed) Trace.endAsyncSection(trace, 0)
            frameResult = frames.finish()
            if (!comparison) {
                Log.i("JPTranslator", "Frames: ${frameResult.label()} total=${frameResult.frames} reports_dropped=${frameResult.reportsDropped}")
            }
        }
        val wallMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        if (collector == null) return outcome to null
        val actual = engine.actualBackend
        val thermalAfter = runCatching { power?.currentThermalStatus }.getOrNull()
        val metrics = RunMetrics(
            screen, config, MeasuredBackend.from(actual), FallbackReason.from(actual),
            ObservedSettings.read(if (actual != null) engine.settingsUsed(config.imageInference.parallel) else ""),
            LoadMetrics.read(if (actual != null) engine.loadProfile else "", engine.completedLoads != loadsBefore),
            resident, collector.totals, wallMs, frameResult.takeIf { it.frames > 0 },
            runCatching { memorySnapshot() }.getOrNull(),
            outcome, collector.image, collector.decodeSummary(), thermalBefore, thermalAfter, collector.ocrMs,
        )
        if (options.enabled && !comparison) {
            update { it.copy(lastMetrics = metrics) }
            Log.i("JPTranslator", metrics.copyText(options.detailed))
        }
        return outcome to metrics
    }

    private fun memorySnapshot(): RunMemory {
        val system = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(system)
        val process = Debug.MemoryInfo()
        Debug.getMemoryInfo(process)
        val debugRss = process.getMemoryStat("summary.total-rss")?.toLongOrNull()?.takeIf { it > 0 }
        val rss = debugRss ?: procRssKiB()
        return RunMemory(rss, system.availMem / 1024)
    }

    private fun procRssKiB(): Long? = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')
                ?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
    }.getOrNull()

    private fun load(
        config: RunConfig = mutable.value.runConfig, directory: File = repackDirectory(), overlapCacheVerify: Boolean = false,
    ): BackendStatus {
        val file = checkNotNull(modelFile()) { "No GGUF found. Import the model or use adb push." }
        return try {
            if (config.extraCpuBuffers && !directory.isDirectory) directory.mkdirs()
            engine.load(file.absolutePath, config, directory.absolutePath.takeIf { directory.isDirectory }.orEmpty(), overlapCacheVerify)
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
        if (mutable.value.restoringComparison) return
        operationCancelled = true
        ResidentInference.cancel(operationOwner)
        update { it.copy(status = "Cancelling…") }
    }

    private fun run(message: String, action: suspend () -> Unit) {
        if (mutable.value.busy) return
        operationCancelled = false
        update { it.copy(busy = true, status = message, progress = null) }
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
                update {
                    it.copy(busy = false, progress = null, backendSwitching = false,
                        restoringComparison = false)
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
