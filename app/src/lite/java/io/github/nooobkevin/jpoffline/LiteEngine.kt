package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.CancellationException

internal enum class LanguagePack(val code: String, val label: String) {
    Japanese("ja", "日本語"), Chinese("zh", "簡體中文"),
}

internal enum class LiteTarget(val id: Int, val code: String, val label: String, val packs: Set<LanguagePack>) {
    Chinese(1, "zh", "簡體中文", setOf(LanguagePack.Japanese, LanguagePack.Chinese)),
    English(2, "en", "English", setOf(LanguagePack.Japanese)),
    TraditionalChinese(3, "zh", "繁體中文", setOf(LanguagePack.Japanese, LanguagePack.Chinese)),
}

internal val LiteTarget.isChinese: Boolean
    get() = this == LiteTarget.Chinese || this == LiteTarget.TraditionalChinese

internal enum class PackStage(val label: String) {
    Checking("檢查中"), Missing("未下載"), Downloading("下載中"), Ready("已就緒"), Failed("失敗"),
}

internal data class PackStatus(val stage: PackStage, val errorCode: Int? = null)

internal fun packStatus(downloaded: Set<LanguagePack>, pack: LanguagePack) =
    PackStatus(if (pack in downloaded) PackStage.Ready else PackStage.Missing)

internal suspend fun downloadPack(
    pack: LanguagePack,
    backend: LiteBackend,
    errorCode: (Exception) -> Int,
    update: (PackStatus) -> Unit,
) {
    update(PackStatus(PackStage.Downloading))
    try {
        backend.download(pack)
        check(pack in backend.downloaded())
        update(PackStatus(PackStage.Ready))
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        update(PackStatus(PackStage.Failed, errorCode(error)))
    }
}

internal interface LiteBackend {
    suspend fun downloaded(): Set<LanguagePack>
    suspend fun download(pack: LanguagePack)
    suspend fun translate(target: LiteTarget, lines: List<String>): List<String>
    suspend fun translateToJapanese(sourceCode: String, lines: List<String>): List<String> = lines
}

internal data class LiteInput(val target: LiteTarget, val lines: List<String>)
internal data class LiteResult(
    val lines: List<String>, val elapsedMs: Long, val requestTranslations: List<String> = emptyList(),
)
internal typealias LiteEngine = SuspendingTranslationEngine<LiteTarget, Set<LanguagePack>, LiteInput, LiteResult>

internal class MlKitEngine(private val backend: LiteBackend) : LiteEngine {
    override val id = 1
    override fun supports(setup: LiteTarget) = true
    override suspend fun prepare(setup: LiteTarget): Set<LanguagePack> =
        backend.downloaded().intersect(setup.packs)

    override suspend fun translate(input: LiteInput): LiteResult {
        check(prepare(input.target).containsAll(input.target.packs)) { "Language packs are not ready." }
        return translateInstalled(input)
    }

    suspend fun translateInstalled(input: LiteInput): LiteResult {
        val start = System.nanoTime()
        val unique = input.lines.filter(String::isNotBlank).distinct()
        val translated = backend.translate(input.target, unique)
        check(translated.size == unique.size)
        val outputs = unique.zip(translated).toMap()
        val results = input.lines.map { outputs[it] ?: it }
        return LiteResult(results, (System.nanoTime() - start) / 1_000_000)
    }

    suspend fun translatePrepared(target: LiteTarget, plan: LiteTextPlan): LiteResult {
        val start = System.nanoTime()
        val translated = if (plan.requests.isEmpty()) emptyList() else backend.translate(target, plan.requests)
        return LiteResult(plan.restore(translated), (System.nanoTime() - start) / 1_000_000, translated)
    }

    suspend fun translateToJapanese(sourceCode: String, lines: List<String>): LiteResult {
        val start = System.nanoTime()
        val unique = lines.filter(String::isNotBlank).distinct()
        val translated = if (unique.isEmpty()) emptyList() else backend.translateToJapanese(sourceCode, unique)
        check(translated.size == unique.size)
        val outputs = unique.zip(translated).toMap()
        return LiteResult(lines.map { outputs[it] ?: it }, (System.nanoTime() - start) / 1_000_000)
    }
}

internal enum class LiteTrial(val code: Int, val label: String) {
    Capture(-1, "capture"), NewClient(0, "new client"), WarmFirst(1, "warm 1/2"), WarmRepeat(2, "warm 2/2"),
}

internal data class LiteBenchmarkRow(
    val engine: Int,
    val target: Int,
    val photo: Boolean,
    val trial: LiteTrial,
    val units: Int,
    val ocrMs: Long,
    val translationMs: Long,
    val totalMs: Long,
    val ok: Boolean,
    val stages: LiteStages = LiteStages(),
    val workers: Int = 4,
)

internal data class LiteStages(
    val openToPreviewMs: Long = -1,
    val warmupDoneMs: Long = -1,
    val warmupMs: Long = -1,
    val captureToOcrMs: Long = -1,
    val ocrToTranslationMs: Long = -1,
    val translationToDrawMs: Long = -1,
    val captureToDrawMs: Long = -1,
    val width: Int = -1,
    val height: Int = -1,
    val processToPreviewMs: Long = -1,
    val captureToFreezeMs: Long = -1,
    val groupingMs: Long = -1,
    val rowMappingMs: Long = -1,
    val overlayPrepMs: Long = -1,
) {
    fun numbers() = listOf(openToPreviewMs, warmupDoneMs, warmupMs, captureToOcrMs, ocrToTranslationMs,
        translationToDrawMs, captureToDrawMs, width, height, processToPreviewMs, captureToFreezeMs)
}

internal fun List<LiteBenchmarkRow>.liteTsv(): String = buildString {
    append("engine\ttarget\tphoto\ttrial\tunits\tocr_ms\ttranslation_ms\ttotal_ms\tok")
    append("\topen_to_preview_ms\twarmup_done_ms\twarmup_ms\tcapture_to_ocr_ms\tocr_to_translation_ms")
    append("\ttranslation_to_draw_ms\tcapture_to_draw_ms\twidth_px\theight_px\tprocess_to_preview_ms\tcapture_to_freeze_ms\tworkers\tgrouping_ms")
    append("\trow_mapping_ms\toverlay_prep_ms")
    for (row in this@liteTsv) {
        with(row) {
            append('\n')
            append((listOf(engine, target, if (photo) 1 else 0, trial.code, units, ocrMs, translationMs,
                totalMs, if (ok) 1 else 0) + stages.numbers() + workers +
                listOf(stages.groupingMs, stages.rowMappingMs, stages.overlayPrepMs)).joinToString("\t"))
        }
    }
}
