package io.github.nooobkevin.jpoffline

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LiteScreen(val label: String) { Image("Image"), Text("Text"), Benchmark("Benchmark") }

internal data class LiteState(
    val screen: LiteScreen = LiteScreen.Image,
    val target: LiteTarget = LiteTarget.Chinese,
    val packs: Map<LanguagePack, PackStatus> = LanguagePack.entries.associateWith { PackStatus(PackStage.Checking) },
    val busy: Boolean = false,
    val status: String = "",
    val image: OcrImage? = null,
    val overlay: Map<Int, String> = emptyMap(),
    val text: String = "",
    val output: String = "",
    val rows: List<LiteBenchmarkRow> = emptyList(),
    val probe: SystemProbe? = null,
) {
    val ready get() = target.packs.all { packs[it]?.stage == PackStage.Ready }
}

internal class LiteModel(private val app: Application) : AndroidViewModel(app) {
    private val backend = MlKitBackend()
    private val engines = listOf(MlKitEngine(backend))
    private val mutable = MutableStateFlow(LiteState())
    val state = mutable.asStateFlow()
    private var deferredUri: Uri? = null

    init { refreshPacks() }

    fun select(screen: LiteScreen) = mutable.update { it.copy(screen = screen) }

    fun target(target: LiteTarget) = mutable.update {
        if (it.busy || target == it.target) it else it.copy(target = target, overlay = emptyMap(), output = "")
    }

    fun text(text: String) = mutable.update { it.copy(text = text, output = "") }

    fun refreshPacks() = run("檢查語言包…") {
        try {
            val downloaded = withContext(Dispatchers.IO) { backend.downloaded() }
            mutable.update { state -> state.copy(packs = LanguagePack.entries.associateWith { packStatus(downloaded, it) }) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            mutable.update { state -> state.copy(packs = LanguagePack.entries.associateWith {
                PackStatus(PackStage.Failed, mlKitErrorCode(error))
            }) }
        }
    }

    fun download() = run("下載語言包…") {
        val current = mutable.value
        for (pack in current.target.packs) {
            if (current.packs[pack]?.stage == PackStage.Ready) continue
            withContext(Dispatchers.IO) {
                downloadPack(pack, backend, ::mlKitErrorCode) { status ->
                    mutable.update { it.copy(packs = it.packs + (pack to status)) }
                }
            }
        }
    }

    fun recognize(uri: Uri) {
        if (mutable.value.busy) {
            deferredUri = uri
            return
        }
        run("正在辨識日文…") {
            mutable.update { it.copy(screen = LiteScreen.Image, image = null, overlay = emptyMap()) }
            val bitmap = withContext(Dispatchers.IO) { decodeOcrBitmap(app.contentResolver, uri) }
            recognizeAndTranslate(bitmap)
        }
    }

    fun recognizeCapture(bitmap: Bitmap) = run("正在辨識日文…") { recognizeAndTranslate(bitmap) }

    private suspend fun ocr(bitmap: Bitmap) = OcrImage(bitmap, recognizeJapanese(bitmap, wholeBlocks = true)
        .filter { it.text.isNotBlank() })

    private suspend fun recognizeAndTranslate(bitmap: Bitmap) {
        val image = ocr(bitmap)
        mutable.update { it.copy(image = image, overlay = emptyMap()) }
        val current = mutable.value
        when {
            image.lines.isEmpty() -> mutable.update { it.copy(status = "找不到日文文字。") }
            current.ready -> translateImage(image, current.target)
            else -> mutable.update { it.copy(status = "辨識完成，請下載語言包。") }
        }
    }

    fun translate() = run("正在離線翻譯…") {
        val current = mutable.value
        if (current.screen == LiteScreen.Image) {
            current.image?.let { translateImage(it, current.target) }
        } else {
            val result = infer(current.target, listOf(current.text))
            mutable.update { it.copy(output = result.lines.single(), status = "${result.elapsedMs} ms") }
        }
    }

    private suspend fun translateImage(image: OcrImage, target: LiteTarget) {
        val result = infer(target, image.lines.map(OcrLine::text))
        mutable.update { it.copy(overlay = result.lines.withIndex().associate { line -> line.index to line.value },
            status = "翻譯：${result.elapsedMs} ms") }
    }

    private suspend fun infer(target: LiteTarget, lines: List<String>): LiteResult = withContext(Dispatchers.IO) {
        engine(target).translate(LiteInput(target, lines))
    }

    private fun engine(target: LiteTarget): LiteEngine = checkNotNull(selectTranslationEngine(engines, target))

    fun benchmark() = run("Benchmark…") {
        val current = mutable.value
        val engineId = engine(current.target).id
        val bitmap = current.image?.bitmap
        mutable.update { it.copy(rows = emptyList()) }
        for (photo in if (bitmap == null) listOf(false) else listOf(true, false)) {
            withContext(Dispatchers.IO) { backend.reset() }
            for (trial in 0..2) {
                val start = SystemClock.elapsedRealtime()
                var ocrMs = 0L
                var units = 0
                var translationMs = -1L
                val ok = try {
                    val lines = if (photo) ocr(checkNotNull(bitmap)).lines.map(OcrLine::text)
                        .also { ocrMs = SystemClock.elapsedRealtime() - start }
                    else listOf("すみません、駅はどこですか？")
                    units = lines.size
                    if (lines.isEmpty()) false else {
                        translationMs = infer(current.target, lines).elapsedMs
                        true
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    false
                }
                val row = LiteBenchmarkRow(engineId, current.target.id, photo, trial, units, ocrMs, translationMs,
                    SystemClock.elapsedRealtime() - start, ok)
                mutable.update { it.copy(rows = it.rows + row) }
            }
        }
    }

    fun probe() = run("正在查詢系統翻譯…") {
        val probe = withContext(Dispatchers.IO) { probeSystemTranslation(app) }
        mutable.update { it.copy(probe = probe) }
    }

    private fun run(message: String, work: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, status = message) }
        viewModelScope.launch {
            try {
                work()
                mutable.update { if (it.status == message) it.copy(status = "") else it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update { it.copy(status = "操作失敗（${mlKitErrorCode(error)}）。請檢查語言包或重試。") }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
            deferredUri?.let { uri -> deferredUri = null; recognize(uri) }
        }
    }

    override fun onCleared() {
        CoroutineScope(Dispatchers.IO).launch { backend.reset() }
    }
}
