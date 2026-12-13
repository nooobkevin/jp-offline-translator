package io.github.nooobkevin.jpoffline

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

private const val LiteImageEdge = 1600
private const val PhotoPackWaitMs = 5_000L
private const val LiveEnabledKey = "live_enabled"
private const val AutoRefineKey = "hymt_auto_refine"
private const val HyMtGpuKey = "hymt_gpu"
private const val RefineUiThrottleMs = 240L

internal sealed interface RefineStage {
    data object Idle : RefineStage
    data object Draft : RefineStage
    data class Refining(val done: Int, val total: Int) : RefineStage
    data object Refined : RefineStage
    data class Failed(val reason: String) : RefineStage
}

internal data class LitePhoto(
    val image: OcrImage,
    val target: LiteTarget,
    val translated: List<String> = emptyList(),
    val prepared: FrozenRows? = null,
    val token: Long = 0,
    val paragraphs: List<OcrParagraph> = emptyList(),
    val id: Long = 0,
    val draftTranslated: List<String> = emptyList(),
    val draftPrepared: FrozenRows? = null,
    val refinedTranslated: List<String> = emptyList(),
    val refinedPrepared: FrozenRows? = null,
    val refineStage: RefineStage = RefineStage.Idle,
    val showingDraft: Boolean = false,
) {
    val hasRefinedContent: Boolean get() = refinedTranslated.isNotEmpty()
    val isShowingRefined: Boolean
        get() = !showingDraft && hasRefinedContent &&
            (refineStage is RefineStage.Refined || refineStage is RefineStage.Refining)
}

internal data class LiteState(
    val target: LiteTarget = LiteTarget.Chinese,
    val packs: Map<LanguagePack, PackStatus> = LanguagePack.entries.associateWith { PackStatus(PackStage.Checking) },
    val packsBusy: Boolean = false,
    val busy: Boolean = false,
    val status: String = "",
    val photo: LitePhoto? = null,
    val text: String = "",
    val output: String = "",
    val rows: List<LiteBenchmarkRow> = emptyList(),
    val probe: SystemProbe? = null,
    val liveEnabled: Boolean = false,
    val liveIntervalMs: Long = 550,
    val liveLayer: LiveLayer? = null,
    val hasHyMtModel: Boolean = false,
    val hyMtModelLabel: String = "",
    val autoRefine: Boolean = true,
    val hyMtGpu: Boolean = false,
    val importingModel: Boolean = false,
    val textRefining: Boolean = false,
    val textFromHyMt: Boolean = false,
) {
    val ready get() = readyFor(target)
    fun readyFor(target: LiteTarget) = target.packs.all { packs[it]?.stage == PackStage.Ready }
}

internal enum class PhotoPacks { Ready, Unavailable, TimedOut }

internal suspend fun StateFlow<LiteState>.awaitPhotoPacks(
    target: LiteTarget,
    onWaiting: () -> Unit,
    refresh: () -> Unit,
    timeoutMs: Long = PhotoPackWaitMs,
): PhotoPacks {
    val initial = value
    val settled = if (target.packs.any { initial.packs[it]?.stage == PackStage.Checking }) {
        onWaiting()
        refresh()
        withTimeoutOrNull(timeoutMs) { first { !it.packsBusy } } ?: return PhotoPacks.TimedOut
    } else initial
    return if (settled.readyFor(target)) PhotoPacks.Ready else PhotoPacks.Unavailable
}

internal suspend fun StateFlow<LiteState>.resumePendingPhoto(
    photo: LitePhoto,
    translate: (LitePhoto) -> Unit,
) {
    fun LiteState.isPending() = this.photo === photo && target == photo.target
    fun LiteState.canTranslate() = !busy && !packsBusy && readyFor(photo.target)
    first { !it.isPending() || it.canTranslate() }
    if (value.let { it.isPending() && it.canTranslate() }) translate(photo)
}

private object LiteRuntime {
    val backend = MlKitBackend()
    val engine = MlKitEngine(backend)
    val recognizer by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
}

internal class LiteModel(private val app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("lite_settings", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(
        LiteState(
            liveEnabled = preferences.getBoolean(LiveEnabledKey, false),
            autoRefine = preferences.getBoolean(AutoRefineKey, true),
            hyMtGpu = preferences.getBoolean(HyMtGpuKey, false),
        ),
    )
    val state = mutable.asStateFlow()
    private var operation: Job? = null
    private var refineJob: Job? = null
    private var refineGeneration = 0L
    private var generation = 0L
    private var drawToken = 0L
    private var latestCapture: Capture? = null
    private var latestPhotoPlan: Pair<Long, LiteTextPlan>? = null
    private var latestDraftRequests: Pair<Long, List<String>>? = null
    private var pendingDraw: Pair<Long, CompletableDeferred<Long>>? = null
    private var opened = -1L
    private var previewMs = -1L
    private var processToPreviewMs = -1L
    private var warmup: Job? = null
    private var warmupDoneMs = -1L
    private var warmupMs = -1L
    private var hyMtModelFile: File? = null
    private val liveThrottle = LiveThrottle()
    private val liveTracker = LiveTracker()
    private val liveCache = LiveTranslationCache()
    private val power by lazy { app.getSystemService(PowerManager::class.java) }
    private var liveJob: Job? = null
    private var liveGeneration = 0L
    private var liveReport = LiveReport(LiveCounts(0, 0, 0, 0))
    private var lastPowerCheck: Long? = null
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private var powerSave = false

    init {
        refreshHyMtModel()
    }

    private data class Capture(
        val started: Long,
        val target: LiteTarget,
        val bitmap: Bitmap,
        var units: Int = 0,
        var photoDrawn: Long = -1,
        var ocrDone: Long = -1,
        var groupingMs: Long = -1,
        var rowMappingMs: Long = -1,
        var overlayPrepMs: Long = -1,
        var translationDone: Long = -1,
        var drawDone: Long = -1,
        var token: Long = -1,
    )

    fun refreshHyMtModel() {
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { HyMtModelStore.locate(app) }
            hyMtModelFile = found
            mutable.update {
                it.copy(
                    hasHyMtModel = found != null,
                    hyMtModelLabel = found?.let { file ->
                        "${file.name} (${HyMtModelStore.formatSize(file.length())})"
                    }.orEmpty(),
                )
            }
        }
    }

    fun importHyMtModel(uri: Uri) {
        if (mutable.value.importingModel) return
        cancelRefinement()
        mutable.update { it.copy(importingModel = true, status = "正在匯入 Hy-MT3 模型…") }
        viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) { HyMtModelStore.importFromUri(app, uri) }
                hyMtModelFile = imported
                mutable.update {
                    it.copy(
                        hasHyMtModel = true,
                        hyMtModelLabel = "${imported.name} (${HyMtModelStore.formatSize(imported.length())})",
                        importingModel = false,
                        status = "Hy-MT3 模型已就緒。",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update {
                    it.copy(
                        importingModel = false,
                        status = error.message ?: "匯入模型失敗，請確認檔案為有效 GGUF。",
                    )
                }
            }
        }
    }

    fun toggleAutoRefine() {
        val next = !mutable.value.autoRefine
        preferences.edit().putBoolean(AutoRefineKey, next).apply()
        mutable.update { it.copy(autoRefine = next) }
    }

    fun toggleHyMtGpu() {
        val next = !mutable.value.hyMtGpu
        preferences.edit().putBoolean(HyMtGpuKey, next).apply()
        mutable.update { it.copy(hyMtGpu = next) }
    }

    fun externalModelDirectory(): String =
        (app.getExternalFilesDir(null) ?: app.filesDir).absolutePath

    fun recordOpen(at: Long): Long {
        if (opened < 0) opened = at
        return opened
    }

    fun startWarmup(at: Long, previewReady: Boolean) {
        if (at != opened) return
        if (previewReady && previewMs < 0) {
            val readyAt = now()
            previewMs = readyAt - at
            processToPreviewMs = readyAt - Process.getStartElapsedRealtime()
        }
        if (warmup != null) return
        warmup = viewModelScope.launch {
            if (previewReady) delay(100)
            refreshPacks()
            val start = now()
            val current = mutable.value
            if (current.busy) return@launch
            try {
                withContext(Dispatchers.IO) {
                    val dummy = Bitmap.createBitmap(96, 48, Bitmap.Config.ARGB_8888)
                    Canvas(dummy).apply {
                        drawColor(Color.WHITE)
                        drawText("日本語", 4f, 32f, Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f })
                    }
                    recognizeJapanese(dummy, LiteRuntime.recognizer, wholeBlocks = false)
                    if (current.ready) LiteRuntime.engine.translateInstalled(LiteInput(current.target, listOf("日本語")))
                }
                if (opened == at) {
                    warmupMs = now() - start
                    warmupDoneMs = now() - at
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                warmupMs = -1
            }
        }
    }

    fun target(target: LiteTarget) {
        if (mutable.value.busy || target == mutable.value.target) return
        pauseLive()
        cancelRefinement()
        mutable.update {
            it.copy(target = target, output = "", textFromHyMt = false, photo = it.photo?.let { photo ->
                LitePhoto(photo.image, target, paragraphs = photo.paragraphs, id = photo.id)
            })
        }
        translate()
    }

    fun text(text: String) = mutable.update { it.copy(text = text, output = "", textFromHyMt = false) }

    fun toggleLive() {
        pauseLive()
        val enabled = !mutable.value.liveEnabled
        preferences.edit().putBoolean(LiveEnabledKey, enabled).apply()
        mutable.update { it.copy(liveEnabled = enabled) }
    }

    fun cycleLiveInterval() {
        mutable.update { it.copy(liveIntervalMs = when (it.liveIntervalMs) {
            450L -> 550L
            550L -> 700L
            else -> 450L
        }) }
    }

    fun pauseLive() {
        liveGeneration++
        liveJob?.cancel()
        liveJob = null
        liveThrottle.pause(now())
        liveTracker.reset()
        mutable.update { it.copy(liveLayer = null) }
    }

    fun liveMetrics() = liveReport.copy(counts = liveThrottle.counts(now()), thermal = thermalStatus)

    @OptIn(ExperimentalGetImage::class)
    fun analyzeLive(frame: CameraAnalysisFrame) {
        val started = now()
        val current = mutable.value
        if (lastPowerCheck?.let { started - it < 1_000 } != true) {
            lastPowerCheck = started
            thermalStatus = power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            powerSave = power?.isPowerSaveMode == true
        }
        val heat = when {
            thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> LiveHeat.Critical
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> LiveHeat.Hot
            else -> LiveHeat.Normal
        }
        val allowed = current.liveEnabled && current.ready && !current.busy && current.photo == null
        if (!liveThrottle.offer(started, current.liveIntervalMs, heat, liveTracker.still, allowed, powerSave)) {
            frame.image.close()
            if (heat == LiveHeat.Critical && current.liveLayer != null) {
                liveTracker.reset()
                mutable.update { it.copy(liveLayer = null) }
            }
            return
        }
        val epoch = liveGeneration
        val rotation = frame.image.imageInfo.rotationDegrees
        val buffer = ImageSize(frame.image.width.toFloat(), frame.image.height.toFloat())
        liveJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val recognized = try {
                    val media = frame.image.image ?: return@launch
                    val input = InputImage.fromMediaImage(media, rotation)
                    withContext(NonCancellable) { LiteRuntime.recognizer.process(input).await() }
                } finally {
                    frame.image.close()
                }
                val recognizedAt = now()
                val paragraphs = withContext(Dispatchers.Default) {
                    groupParagraphs(recognized.toOcrLines(false, includeElements = true)).filter {
                        val script = it.line.text.rowScript()
                        script == RowScript.Japanese || script == RowScript.Mixed
                    }
                }
                val groupingMs = now() - recognizedAt
                val imageSize = if (rotation % 180 == 0) buffer else ImageSize(buffer.height, buffer.width)
                val imageBounds = ImageRect(0f, 0f, imageSize.width, imageSize.height)
                val tracked = liveTracker.observe(paragraphs.take(32).mapNotNull { (paragraph) ->
                    val box = paragraph.region?.bounds?.intersect(imageBounds) ?: return@mapNotNull null
                    LiveParagraph(paragraph.text, ImageRect(box.left / imageSize.width, box.top / imageSize.height,
                        box.right / imageSize.width, box.bottom / imageSize.height))
                })
                val mtStart = now()
                val (translations, misses) = liveCache.translate(current.target, tracked) {
                    val plan = withContext(Dispatchers.Default) { planLiteText(it, current.target == LiteTarget.Chinese) }
                    withContext(Dispatchers.IO) { LiteRuntime.engine.translatePrepared(current.target, plan).lines }
                }
                val mtMs = if (misses == 0) 0 else now() - mtStart
                val overlays = withContext(Dispatchers.Default) {
                    tracked.mapIndexedNotNull { index, paragraph ->
                        val bounds = projectLiveBox(paragraph.box, buffer, rotation, frame.viewport) { point ->
                            val coords = floatArrayOf(point.x, point.y)
                            frame.bufferToView.mapPoints(coords)
                            ImagePoint(coords[0], coords[1])
                        } ?: return@mapIndexedNotNull null
                        val color = 0xff202124.toInt()
                        prepareParagraphOverlay(OverlayLabel(OverlayLineBox(index, bounds), translations[index], color))
                    }
                }
                if (epoch == liveGeneration && thermalStatus < PowerManager.THERMAL_STATUS_CRITICAL) {
                    mutable.update { it.copy(liveLayer = LiveLayer(frame.viewport, overlays)) }
                    liveReport = LiveReport(liveThrottle.counts(now()), recognizedAt - started,
                        groupingMs, mtMs, now() - started, misses, thermalStatus)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (epoch == liveGeneration) {
                    liveTracker.reset()
                    mutable.update { it.copy(liveLayer = null) }
                }
            } finally {
                if (epoch == liveGeneration) liveThrottle.finish(now())
            }
        }
    }

    fun translateText() = run("Translating offline…") {
        val current = mutable.value
        val source = current.text.trim()
        if (source.isEmpty()) return@run
        if (current.ready) {
            val plan = withContext(Dispatchers.Default) {
                planTypedLiteText(current.text, current.target == LiteTarget.Chinese)
            }
            val result = withContext(Dispatchers.IO) { LiteRuntime.engine.translatePrepared(current.target, plan) }
            mutable.update { it.copy(output = result.lines.joinToString(""), textFromHyMt = false) }
        }
        val modelFile = hyMtModelFile ?: return@run
        val config = hyMtConfig(modelFile)
        val prompt = buildPlainTextRefinePrompt(source, current.target)
        mutable.update { it.copy(textRefining = true, status = "Hy-MT3 精翻中…") }
        try {
            val assembled = StringBuilder()
            val pending = ByteArrayOutputStream()
            var lastUi = 0L
            withContext(LiteHyMtRuntime.worker) {
                LiteHyMtRuntime.operations.withLock {
                    LiteHyMtRuntime.engine.cancel(false)
                    LiteHyMtRuntime.engine.prepare(config)
                    LiteHyMtRuntime.engine.translate(config, prompt.prefix, prompt.body, prompt.cap) { bytes ->
                        pending.write(bytes)
                        val chunk = decodeCompleteUtf8(pending)
                        if (chunk.isNotEmpty()) {
                            assembled.append(chunk)
                            val t = now()
                            if (t - lastUi >= 120L) {
                                lastUi = t
                                val snapshot = assembled.toString().trim()
                                mutable.update { it.copy(output = snapshot, textFromHyMt = true) }
                            }
                        }
                    }
                }
            }
            val tail = pending.toByteArray()
            if (tail.isNotEmpty()) assembled.append(tail.decodeToString())
            val finalOutput = assembled.toString().trim()
            if (finalOutput.isNotEmpty()) {
                mutable.update { it.copy(output = finalOutput, textFromHyMt = true) }
            }
        } catch (error: CancellationException) {
            LiteHyMtRuntime.engine.cancel(true)
            throw error
        } catch (_: Exception) {
            // Keep ML Kit draft if Hy-MT3 fails
        } finally {
            mutable.update { it.copy(textRefining = false, status = "") }
        }
    }

    fun checkPacks() {
        viewModelScope.launch { refreshPacks() }
    }

    private suspend fun refreshPacks() = packs {
        val downloaded = withContext(Dispatchers.IO) { LiteRuntime.backend.downloaded() }
        mutable.update { state -> state.copy(packs = LanguagePack.entries.associateWith { packStatus(downloaded, it) }) }
    }

    fun download() {
        viewModelScope.launch {
            packs {
                val current = mutable.value
                for (pack in current.target.packs) {
                    if (current.packs[pack]?.stage == PackStage.Ready) continue
                    withContext(Dispatchers.IO) {
                        downloadPack(pack, LiteRuntime.backend, ::mlKitErrorCode) { status ->
                            mutable.update { it.copy(packs = it.packs + (pack to status)) }
                        }
                    }
                }
            }
            translate()
        }
    }

    private suspend fun packs(work: suspend () -> Unit) {
        if (mutable.value.packsBusy) return
        mutable.update { it.copy(packsBusy = true) }
        try {
            work()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            mutable.update { state -> state.copy(packs = LanguagePack.entries.associateWith {
                PackStatus(PackStage.Failed, mlKitErrorCode(error))
            }) }
        } finally {
            mutable.update { it.copy(packsBusy = false) }
        }
    }

    fun recognize(uri: Uri) {
        val started = now()
        closePhoto()
        run("Opening photo…") {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    decodeOcrBitmap(app.contentResolver, uri, LiteImageEdge * 3 / 2)
                } catch (_: java.io.IOException) {
                    throw UnreadablePhoto()
                } catch (_: IllegalStateException) {
                    throw UnreadablePhoto()
                } catch (_: SecurityException) {
                    throw UnreadablePhoto()
                }
            }
            recognizeAndTranslate(bitmap, started)
        }
    }

    fun recognizeCapture(bitmap: Bitmap, started: Long) =
        run("Reading Japanese…") { recognizeAndTranslate(bitmap, started) }

    private data class PhotoOcr(val photo: LitePhoto, val recognizedAt: Long, val groupingMs: Long)

    private suspend fun ocr(bitmap: Bitmap, target: LiteTarget, id: Long) = withContext(Dispatchers.Default) {
        val lines = recognizeJapanese(bitmap, LiteRuntime.recognizer, wholeBlocks = false, includeElements = true)
        val recognizedAt = now()
        val paragraphs = groupParagraphs(lines)
        PhotoOcr(LitePhoto(OcrImage(bitmap, lines), target, paragraphs = paragraphs, id = id), recognizedAt, now() - recognizedAt)
    }

    private suspend fun recognizeAndTranslate(source: Bitmap, started: Long) {
        if (source.isRecycled) throw UnreadablePhoto()
        val bitmap = withContext(Dispatchers.Default) {
            val longest = maxOf(source.width, source.height)
            if (longest <= LiteImageEdge) source else {
                val ratio = LiteImageEdge.toDouble() / longest
                Bitmap.createScaledBitmap(source, (source.width * ratio).roundToInt().coerceAtLeast(1),
                    (source.height * ratio).roundToInt().coerceAtLeast(1), true)
            }
        }
        val capture = Capture(started, mutable.value.target, bitmap)
        latestCapture = capture
        mutable.update { it.copy(photo = LitePhoto(OcrImage(bitmap, emptyList()), it.target, id = started), status = "Reading Japanese…") }
        val (photo, recognizedAt, groupingMs) = ocr(bitmap, capture.target, started)
        capture.ocrDone = recognizedAt
        capture.groupingMs = groupingMs
        capture.units = photo.paragraphs.size
        mutable.update { it.copy(photo = photo) }
        if (photo.paragraphs.isEmpty()) {
            mutable.update { it.copy(status = "No text found.") }
            return
        }
        val plan = planPhoto(photo)
        if (plan.requests.isEmpty()) {
            translatePhoto(photo, LiteRuntime.engine, capture, plan = plan)
            return
        }
        when (state.awaitPhotoPacks(capture.target,
            onWaiting = { mutable.update { it.copy(status = "Checking offline language packs…") } },
            refresh = ::checkPacks,
        )) {
            PhotoPacks.Ready -> translatePhoto(photo, LiteRuntime.engine, capture, plan = plan)
            PhotoPacks.Unavailable -> {
                if (mutable.value.hasHyMtModel) {
                    latestPhotoPlan = photo.id to plan
                    latestDraftRequests = photo.id to plan.requests
                    startRefinement(photo, plan, plan.requests)
                } else {
                    mutable.update { it.copy(status = "Download the offline language packs to translate.") }
                }
            }
            PhotoPacks.TimedOut -> {
                mutable.update {
                    it.copy(status = "Still waiting for offline packs. This photo will translate when they’re ready.")
                }
                viewModelScope.launch {
                    state.resumePendingPhoto(photo) { pending ->
                        run("Translating offline…") {
                            translatePhoto(pending, LiteRuntime.engine, capture, plan = plan)
                        }
                    }
                }
            }
        }
    }

    fun translate() {
        val current = mutable.value
        val photo = current.photo ?: return
        if (photo.paragraphs.isEmpty()) return
        run("Translating offline…") {
            val plan = planPhoto(photo)
            if (plan.requests.isEmpty() || mutable.value.readyFor(photo.target)) {
                translatePhoto(photo, LiteRuntime.engine, plan = plan)
            } else if (mutable.value.hasHyMtModel) {
                latestPhotoPlan = photo.id to plan
                latestDraftRequests = photo.id to plan.requests
                startRefinement(photo, plan, plan.requests)
            } else {
                mutable.update { it.copy(status = "Download the offline language packs to translate.") }
            }
        }
    }

    private suspend fun planPhoto(photo: LitePhoto) = withContext(Dispatchers.Default) {
        planLiteSources(photo.paragraphs.map(OcrParagraph::source), photo.target == LiteTarget.Chinese)
    }

    private data class PhotoInference(
        val result: LiteResult, val translatedAt: Long, val rowMappingMs: Long, val overlayPrepMs: Long,
    )

    private suspend fun translatePhoto(
        photo: LitePhoto,
        engine: MlKitEngine,
        capture: Capture? = null,
        draw: CompletableDeferred<Long>? = null,
        plan: LiteTextPlan? = null,
    ): PhotoInference {
        mutable.update { it.copy(status = "Translating offline…") }
        val preparedText = plan ?: planPhoto(photo)
        val result = withContext(Dispatchers.IO) { engine.translatePrepared(photo.target, preparedText) }
        val done = now()
        val (prepared, mappingMs, prepMs) = withContext(Dispatchers.Default) {
            val started = now()
            val rows = mapLiteRows(photo.image.lines, photo.paragraphs, preparedText, result.lines)
            val mapped = now()
            val overlays = prepareFrozenRows(photo.image, rows)
            Triple(overlays, mapped - started, now() - mapped)
        }
        val token = ++drawToken
        val stage = if (preparedText.requests.isNotEmpty()) RefineStage.Draft else RefineStage.Idle
        val translated = photo.copy(
            translated = result.lines,
            prepared = prepared,
            token = token,
            draftTranslated = result.lines,
            draftPrepared = prepared,
            refineStage = stage,
            showingDraft = false,
        )
        capture?.let {
            it.translationDone = done
            it.rowMappingMs = mappingMs
            it.overlayPrepMs = prepMs
            it.token = token
        }
        if (draw != null) pendingDraw = token to draw
        mutable.update { it.copy(photo = translated, status = "") }
        if (draw == null && preparedText.requests.isNotEmpty()) {
            latestPhotoPlan = translated.id to preparedText
            val draftPerRequest = extractDraftPerRequest(preparedText, result.lines)
            latestDraftRequests = translated.id to draftPerRequest
            val snapshot = mutable.value
            if (snapshot.hasHyMtModel && snapshot.autoRefine) {
                startRefinement(translated, preparedText, draftPerRequest)
            }
        }
        return PhotoInference(result, done, mappingMs, prepMs)
    }

    private fun extractDraftPerRequest(plan: LiteTextPlan, draftLines: List<String>): List<String> {
        val fallback = plan.requests.toMutableList()
        if (draftLines.size != plan.units.size) return fallback
        val byRequest = HashMap<String, String>(plan.requests.size)
        for ((unit, line) in plan.units.zip(draftLines)) {
            val sends = unit.filter(LiteSpan::send)
            if (sends.size == 1 && unit.size == 1) {
                byRequest.putIfAbsent(sends.first().text, line)
            }
        }
        return plan.requests.map { byRequest[it] ?: it }
    }

    fun refineCurrentPhoto() {
        val photo = mutable.value.photo ?: return
        if (!mutable.value.hasHyMtModel) return
        if (photo.refineStage is RefineStage.Refining) return
        viewModelScope.launch {
            val plan = latestPhotoPlan?.takeIf { it.first == photo.id }?.second ?: planPhoto(photo)
            if (plan.requests.isEmpty()) return@launch
            val seeds = latestDraftRequests?.takeIf { it.first == photo.id }?.second ?: plan.requests
            startRefinement(photo, plan, seeds)
        }
    }

    fun cancelRefinement() {
        refineGeneration++
        LiteHyMtRuntime.engine.cancel(true)
        refineJob?.cancel()
        refineJob = null
        mutable.update { state ->
            val current = state.photo ?: return@update state
            if (current.refineStage !is RefineStage.Refining) return@update state
            val nextStage = if (current.hasRefinedContent) RefineStage.Refined else RefineStage.Draft
            state.copy(photo = current.copy(refineStage = nextStage))
        }
    }

    fun toggleDraftView() {
        mutable.update { state ->
            val photo = state.photo ?: return@update state
            if (!photo.hasRefinedContent || photo.draftTranslated.isEmpty()) return@update state
            val showDraft = !photo.showingDraft
            val nextTranslated = if (showDraft) photo.draftTranslated else photo.refinedTranslated
            val nextPrepared = if (showDraft) photo.draftPrepared else photo.refinedPrepared
            state.copy(
                photo = photo.copy(
                    showingDraft = showDraft,
                    translated = nextTranslated,
                    prepared = nextPrepared,
                    token = ++drawToken,
                ),
            )
        }
    }

    private fun hyMtConfig(modelFile: File) = LiteHyMtConfig(
        path = modelFile.absolutePath,
        gpu = mutable.value.hyMtGpu,
        threads = 4,
        batchThreads = 4,
        microbatch = 128,
        cacheDirectory = HyMtModelStore.cacheDirectory(app).absolutePath,
    )

    private fun startRefinement(photo: LitePhoto, plan: LiteTextPlan, seedRequests: List<String>) {
        val modelFile = hyMtModelFile ?: return
        val items = plan.requests.mapIndexed { index, source -> HyMtBatchItem(index, source) }
        if (items.isEmpty()) return
        cancelRefinement()
        val epoch = ++refineGeneration
        val photoId = photo.id
        val photoTarget = photo.target
        val total = items.size
        val config = hyMtConfig(modelFile)
        mutable.update { state ->
            val current = state.photo?.takeIf { it.id == photoId && it.target == photoTarget } ?: return@update state
            state.copy(photo = current.copy(refineStage = RefineStage.Refining(0, total)))
        }
        refineJob = viewModelScope.launch {
            val merged = seedRequests.toMutableList()
            var doneCount = 0
            var lastPublishMs = 0L
            var dirty = false

            suspend fun publishProgress(force: Boolean) {
                val t = now()
                if (!force && (!dirty || t - lastPublishMs < RefineUiThrottleMs)) return
                lastPublishMs = t
                dirty = false
                val snapshot = merged.toList()
                val restored = plan.restore(snapshot)
                val overlays = withContext(Dispatchers.Default) {
                    val rows = mapLiteRows(photo.image.lines, photo.paragraphs, plan, restored)
                    prepareFrozenRows(photo.image, rows)
                }
                if (epoch != refineGeneration) return
                mutable.update { state ->
                    val current = state.photo?.takeIf { it.id == photoId && it.target == photoTarget } ?: return@update state
                    val nextToken = if (!current.showingDraft) ++drawToken else current.token
                    state.copy(
                        photo = current.copy(
                            translated = if (current.showingDraft) current.translated else restored,
                            prepared = if (current.showingDraft) current.prepared else overlays,
                            token = nextToken,
                            refinedTranslated = restored,
                            refinedPrepared = overlays,
                            refineStage = RefineStage.Refining(doneCount, total),
                        ),
                    )
                }
            }

            try {
                val batches = chunkRefineItems(items)
                withContext(LiteHyMtRuntime.worker) {
                    LiteHyMtRuntime.operations.withLock {
                        if (epoch != refineGeneration) return@withLock
                        LiteHyMtRuntime.engine.cancel(false)
                        LiteHyMtRuntime.engine.prepare(config)
                        for (batch in batches) {
                            if (epoch != refineGeneration || LiteHyMtRuntime.engine.isCancelled()) break
                            val sources = batch.map(HyMtBatchItem::source)
                            val prompt = buildRefineBatchPrompt(sources, photoTarget)
                            val parser = StreamingRowParser(sources) { localIdx, refined ->
                                val globalIdx = batch[localIdx].index
                                merged[globalIdx] = refined
                                doneCount = (doneCount + 1).coerceAtMost(total)
                                dirty = true
                                val t = now()
                                if (t - lastPublishMs >= RefineUiThrottleMs) {
                                    lastPublishMs = t
                                    dirty = false
                                    val snapshot = merged.toList()
                                    val progressDone = doneCount
                                    viewModelScope.launch(Dispatchers.Default) {
                                        if (epoch != refineGeneration) return@launch
                                        val restored = plan.restore(snapshot)
                                        val overlays = prepareFrozenRows(
                                            photo.image,
                                            mapLiteRows(photo.image.lines, photo.paragraphs, plan, restored),
                                        )
                                        if (epoch != refineGeneration) return@launch
                                        mutable.update { state ->
                                            val current = state.photo?.takeIf { it.id == photoId && it.target == photoTarget }
                                                ?: return@update state
                                            val nextToken = if (!current.showingDraft) ++drawToken else current.token
                                            state.copy(
                                                photo = current.copy(
                                                    translated = if (current.showingDraft) current.translated else restored,
                                                    prepared = if (current.showingDraft) current.prepared else overlays,
                                                    token = nextToken,
                                                    refinedTranslated = restored,
                                                    refinedPrepared = overlays,
                                                    refineStage = RefineStage.Refining(progressDone, total),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                            LiteHyMtRuntime.engine.translate(config, prompt.prefix, prompt.body, prompt.cap) { bytes ->
                                parser.append(bytes)
                            }
                            parser.finish()
                            publishProgress(force = true)
                        }
                    }
                }
                if (epoch == refineGeneration) {
                    val finalRestored = plan.restore(merged)
                    val finalOverlays = withContext(Dispatchers.Default) {
                        prepareFrozenRows(photo.image, mapLiteRows(photo.image.lines, photo.paragraphs, plan, finalRestored))
                    }
                    mutable.update { state ->
                        val current = state.photo?.takeIf { it.id == photoId && it.target == photoTarget } ?: return@update state
                        val nextToken = if (!current.showingDraft) ++drawToken else current.token
                        state.copy(
                            photo = current.copy(
                                translated = if (current.showingDraft) current.translated else finalRestored,
                                prepared = if (current.showingDraft) current.prepared else finalOverlays,
                                token = nextToken,
                                refinedTranslated = finalRestored,
                                refinedPrepared = finalOverlays,
                                refineStage = RefineStage.Refined,
                            ),
                        )
                    }
                }
            } catch (error: CancellationException) {
                LiteHyMtRuntime.engine.cancel(true)
                throw error
            } catch (error: Exception) {
                if (epoch == refineGeneration) {
                    mutable.update { state ->
                        val current = state.photo?.takeIf { it.id == photoId && it.target == photoTarget } ?: return@update state
                        state.copy(photo = current.copy(refineStage = RefineStage.Failed(error.message ?: "精翻失敗")))
                    }
                }
            }
        }
    }

    fun overlayDrawn(token: Long, time: Long) {
        latestCapture?.let { if (it.token == token && it.drawDone < 0) it.drawDone = time }
        pendingDraw?.let { (expected, draw) -> if (expected == token) draw.complete(time) }
    }

    fun photoDrawn(bitmap: Bitmap, time: Long) {
        latestCapture?.let { if (it.bitmap === bitmap && it.photoDrawn < 0) it.photoDrawn = time }
    }

    fun closePhoto() {
        generation++
        operation?.cancel()
        cancelRefinement()
        pendingDraw = null
        latestCapture = null
        latestPhotoPlan = null
        latestDraftRequests = null
        mutable.update { it.copy(photo = null, busy = false, status = "") }
    }

    override fun onCleared() {
        cancelRefinement()
        super.onCleared()
    }

    private suspend fun infer(engine: MlKitEngine, target: LiteTarget, lines: List<String>) =
        withContext(Dispatchers.IO) { engine.translateInstalled(LiteInput(target, lines)) }

    private fun stages() = LiteStages(previewMs, warmupDoneMs, warmupMs, processToPreviewMs = processToPreviewMs)

    fun benchmark() = run("Benchmark…") {
        cancelRefinement()
        val current = mutable.value
        val bitmap = current.photo?.image?.bitmap?.takeUnless(Bitmap::isRecycled)
        val capture = latestCapture?.takeIf { it.bitmap === bitmap }
        val observed = capture?.let {
            LiteBenchmarkRow(1, it.target.id, true, LiteTrial.Capture, it.units, -1,
                elapsed(it.ocrDone, it.translationDone), elapsed(it.started, it.translationDone),
                it.translationDone >= 0, stages().copy(
                    captureToOcrMs = elapsed(it.started, it.ocrDone),
                    ocrToTranslationMs = elapsed(it.ocrDone, it.translationDone),
                    translationToDrawMs = elapsed(it.translationDone, it.drawDone),
                    captureToDrawMs = elapsed(it.started, it.drawDone),
                    captureToFreezeMs = elapsed(it.started, it.photoDrawn),
                    groupingMs = it.groupingMs,
                    rowMappingMs = it.rowMappingMs,
                    overlayPrepMs = it.overlayPrepMs,
                    width = it.bitmap.width, height = it.bitmap.height,
                ))
        }
        mutable.update { it.copy(rows = listOfNotNull(observed)) }
        val groups = if (bitmap == null) listOf(false to 4) else listOf(true to 4, true to 1, false to 4)
        for ((photo, workers) in groups) {
            val backend = MlKitBackend(workers)
            val engine = MlKitEngine(backend)
            try {
                for (trial in listOf(LiteTrial.NewClient, LiteTrial.WarmFirst, LiteTrial.WarmRepeat)) {
                    val start = now()
                    var ocrDone = -1L
                    var groupingMs = -1L
                    var rowMappingMs = -1L
                    var overlayPrepMs = -1L
                    var translationDone = -1L
                    var units = 0
                    var translationMs = -1L
                    var drawDone = -1L
                    val ok = try {
                        if (photo) {
                            val (recognizedPhoto, recognizedAt, groupedIn) = ocr(checkNotNull(bitmap), current.target, checkNotNull(current.photo).id)
                            ocrDone = recognizedAt
                            groupingMs = groupedIn
                            units = recognizedPhoto.paragraphs.size
                            if (units > 0) {
                                val drawn = CompletableDeferred<Long>()
                                val (result, done, mappingMs, prepMs) =
                                    translatePhoto(recognizedPhoto, engine, draw = drawn)
                                translationDone = done
                                translationMs = result.elapsedMs
                                rowMappingMs = mappingMs
                                overlayPrepMs = prepMs
                                drawDone = withTimeoutOrNull(1_000) { drawn.await() } ?: -1
                                pendingDraw = null
                            }
                        } else {
                            units = 1
                            translationMs = infer(engine, current.target, listOf("すみません、駅はどこですか？")).elapsedMs
                            translationDone = now()
                        }
                        translationDone >= 0
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        false
                    }
                    val row = LiteBenchmarkRow(engine.id, current.target.id, photo, trial, units, elapsed(start, ocrDone),
                        translationMs, elapsed(start, translationDone), ok, stages().copy(
                            ocrToTranslationMs = elapsed(ocrDone, translationDone),
                            translationToDrawMs = elapsed(translationDone, drawDone),
                            groupingMs = groupingMs,
                            rowMappingMs = rowMappingMs,
                            overlayPrepMs = overlayPrepMs,
                            width = if (photo) bitmap?.width ?: -1 else -1,
                            height = if (photo) bitmap?.height ?: -1 else -1,
                        ), workers)
                    mutable.update { it.copy(rows = it.rows + row) }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { backend.close() }
            }
        }
        mutable.update { it.copy(status = "") }
    }

    fun probe() = run("Checking system translation…") {
        val probe = withContext(Dispatchers.IO) { probeSystemTranslation(app) }
        mutable.update { it.copy(probe = probe) }
    }

    private fun run(message: String, work: suspend () -> Unit) {
        if (mutable.value.busy) return
        pauseLive()
        val current = ++generation
        mutable.update { it.copy(busy = true, status = message) }
        operation = viewModelScope.launch {
            try {
                work()
                mutable.update { if (it.status == message) it.copy(status = "") else it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val code = mlKitErrorCode(error)
                val status = when {
                    error is UnreadablePhoto -> "Could not read the selected photo. Pick another image."
                    code >= 0 -> "ML Kit error ($code). Check the offline packs or retry."
                    else -> "Operation failed. Please retry."
                }
                mutable.update { it.copy(status = status) }
            } finally {
                if (current == generation) mutable.update { it.copy(busy = false) }
            }
        }
    }
}

private class UnreadablePhoto : Exception()

private fun now() = SystemClock.elapsedRealtime()
private fun elapsed(start: Long, end: Long) = if (start >= 0 && end >= start) end - start else -1
