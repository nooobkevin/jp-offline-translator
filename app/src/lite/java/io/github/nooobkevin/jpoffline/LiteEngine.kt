package io.github.nooobkevin.jpoffline

internal enum class LanguagePack(val code: String, val label: String) {
    Japanese("ja", "日本語"), Chinese("zh", "簡體中文"),
}

internal enum class LiteTarget(val id: Int, val code: String, val label: String, val packs: Set<LanguagePack>) {
    Chinese(1, "zh", "簡體中文", setOf(LanguagePack.Japanese, LanguagePack.Chinese)),
    English(2, "en", "English", setOf(LanguagePack.Japanese)),
}

internal enum class PackStage(val label: String) {
    Checking("檢查中"), Missing("未下載"), Downloading("下載中"), Ready("已就緒"), Failed("失敗"),
}

internal data class PackStatus(val stage: PackStage, val errorCode: Int? = null)

internal fun packStatus(downloaded: Set<LanguagePack>, pack: LanguagePack) =
    PackStatus(if (pack in downloaded) PackStage.Ready else PackStage.Missing)

internal fun downloadPack(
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
        update(PackStatus(PackStage.Failed, errorCode(error)))
    }
}

internal interface LiteBackend {
    fun downloaded(): Set<LanguagePack>
    fun download(pack: LanguagePack)
    fun translate(target: LiteTarget, lines: List<String>): List<String>
}

internal data class LiteInput(val target: LiteTarget, val lines: List<String>)
internal data class LiteResult(val lines: List<String>, val elapsedMs: Long)
internal typealias LiteEngine = TranslationEngine<LiteTarget, Set<LanguagePack>, LiteInput, LiteResult>

internal class MlKitEngine(private val backend: LiteBackend) : LiteEngine {
    override val id = 1
    override fun supports(setup: LiteTarget) = true
    override fun prepare(setup: LiteTarget): Set<LanguagePack> =
        backend.downloaded().intersect(setup.packs)

    override fun translate(input: LiteInput): LiteResult {
        check(prepare(input.target).containsAll(input.target.packs)) { "Language packs are not ready." }
        return translateInstalled(input)
    }

    fun translateInstalled(input: LiteInput): LiteResult {
        val start = System.nanoTime()
        val unique = input.lines.filter(String::isNotBlank).distinct()
        val translated = backend.translate(input.target, unique)
        check(translated.size == unique.size)
        val outputs = unique.zip(translated).toMap()
        val results = input.lines.map { outputs[it] ?: it }
        return LiteResult(results, (System.nanoTime() - start) / 1_000_000)
    }
}

internal data class LiteBenchmarkRow(
    val engine: Int,
    val target: Int,
    val photo: Boolean,
    val trial: Int,
    val units: Int,
    val ocrMs: Long,
    val translationMs: Long,
    val totalMs: Long,
    val ok: Boolean,
    val stages: LiteStages = LiteStages(),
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
) {
    fun numbers() = listOf(openToPreviewMs, warmupDoneMs, warmupMs, captureToOcrMs, ocrToTranslationMs,
        translationToDrawMs, captureToDrawMs, width, height)
}

internal fun List<LiteBenchmarkRow>.liteTsv(): String = buildString {
    append("engine\ttarget\tphoto\ttrial\tunits\tocr_ms\ttranslation_ms\ttotal_ms\tok")
    append("\topen_to_preview_ms\twarmup_done_ms\twarmup_ms\tcapture_to_ocr_ms\tocr_to_translation_ms")
    append("\ttranslation_to_draw_ms\tcapture_to_draw_ms\twidth_px\theight_px")
    for (row in this@liteTsv) {
        with(row) {
            append('\n')
            append((listOf(engine, target, if (photo) 1 else 0, trial, units, ocrMs, translationMs,
                totalMs, if (ok) 1 else 0) + stages.numbers()).joinToString("\t"))
        }
    }
}
