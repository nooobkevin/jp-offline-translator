package io.github.nooobkevin.jpoffline

import java.util.Locale
import kotlin.math.ceil

internal const val METRICS_PREF = "performance_metrics"
internal const val DETAILED_METRICS_PREF = "performance_metrics_detailed"

internal data class MetricsOptions(val enabled: Boolean = false, val detailed: Boolean = false)

internal enum class WarmMode(val nativeCode: Int, val label: String) {
    DEFAULT(0, "prefix-on draft-off"),
    NO_PREFIX(1, "prefix-off draft-off"),
    DRAFT(2, "prefix-on draft-on (experimental)"),
}

internal enum class ImageInference(
    val label: String,
    val parallel: Boolean = false,
    val copyPrefix: Boolean = false,
    val width: Int = 8,
) {
    PAGE("whole page"),
    LINE_SEQUENTIAL("independent lines sequential"),
    LINE_BATCH("independent lines parallel (up to 8)", parallel = true),
    LINE_COPY("independent lines parallel + prefix copy", parallel = true, copyPrefix = true),
    LINE_COPY_WIDE("independent lines + prefix copy (up to 16, 3/4 big cores)",
        parallel = true, copyPrefix = true, width = 16),
    LINE_COPY_WIDE_SYSTEM("independent lines + prefix copy (up to 16, 4/6 system cores)",
        parallel = true, copyPrefix = true, width = 16),
    LINE_OCR_SERIAL("independent lines + OCR then prefix", parallel = true, copyPrefix = true),
    LINE_OCR_OVERLAP("independent lines + OCR overlapping prefix", parallel = true, copyPrefix = true);

    val runsOcr get() = this == LINE_OCR_SERIAL || this == LINE_OCR_OVERLAP
}

internal data class RunConfig(
    val backend: BackendPreference,
    val threads: Int = 4,
    val cpu: CpuTuning? = null,
    val warmMode: WarmMode = WarmMode.DEFAULT,
    val imageInference: ImageInference = ImageInference.PAGE,
) {
    val tuning get() = cpu ?: CpuTuning(batchThreads = threads, residentPool = false)
    val extraCpuBuffers get() = backend != BackendPreference.CPU || tuning.extraBuffers

    fun settings() = with(tuning) {
        "decode=$threads prefill=$batchThreads ubatch=$microbatch " +
            "affinity=${if (cpu == null) "n/a" else if (bigCores) "big cores" else "system"} " +
            "flash=${if (flashAuto) "auto" else "off"} mmap=auto " +
            "pool=${if (cpu == null) "n/a" else if (residentPool) "resident" else "default"} kv=f16 " +
            "extra_buffers=${if (backend != BackendPreference.CPU) "n/a" else if (extraBuffers) "on" else "off"} " +
            "warm_mode=${warmMode.nativeCode} image_inference=${imageInference.name}"
    }
}

internal enum class RunOutcome { OK, EMPTY, ERROR }

internal data class RunMemory(val rssKiB: Long?, val availableKiB: Long)
internal data class DeviceInfo(val manufacturer: String, val model: String) {
    fun label() = "$manufacturer $model".replace(Regex("""[\p{Cntrl}\s]+"""), " ").trim()
}

internal data class ImageCounts(
    val lines: Int, val requests: Int, val fallbackRows: Int, val keptChunks: Int, val linesSubmitted: Int? = null,
)

internal data class DecodeSummary(
    val count: Int,
    val mean: Double,
    val p50: Double,
    val p95: Double,
    val p99: Double,
    val max: Double,
    val slowest: List<IndexedValue<Double>>,
) {
    companion object {
        fun of(samples: List<Double>): DecodeSummary? {
            if (samples.isEmpty()) return null
            val sorted = samples.sorted()
            fun percentile(fraction: Double) = sorted[ceil(samples.size * fraction).toInt() - 1]
            return DecodeSummary(samples.size, samples.average(), percentile(0.5), percentile(0.95),
                percentile(0.99), sorted.last(), samples.withIndex().sortedByDescending { it.value }.take(5))
        }
    }
}

internal data class InferenceTotals(
    val prefillTokens: Int = 0,
    val decodeTokens: Int = 0,
    val reusedTokens: Int = 0,
    val prefillMs: Double = 0.0,
    val decodeMs: Double = 0.0,
    val contextMs: Double = 0.0,
    val firstTokenMs: Double? = null,
    val samplingMs: Double = 0.0,
    val gpuPrefillWaitMs: Double = 0.0,
    val gpuDecodeWaitMs: Double = 0.0,
    val draftProposed: Int = 0,
    val draftAccepted: Int = 0,
    val sequences: Int = 0,
    val sequenceTokens: List<Int> = emptyList(),
    val sequencePromptTokens: List<Int> = emptyList(),
    val copiedPrefixTokens: Int = 0,
    val preparedPrefixMs: Double = 0.0,
    val firstTokenRunMs: Double? = null,
)

internal class MetricsCollector(val detailed: Boolean) {
    var totals = InferenceTotals()
        private set
    var image: ImageCounts? = null
    var ocrMs: Double? = null
    var startNs = 0L
    private var firstTokenOffsetMs: Double? = null
    private val samples = mutableListOf<Double>()

    fun markFirstTokenOffset(nowNs: Long) {
        firstTokenOffsetMs = (nowNs - startNs) / 1e6
    }

    fun add(stats: InferenceStats) {
        val first = stats.firstTokenMs.takeIf { it >= 0 }
        totals = with(totals) {
            InferenceTotals(prefillTokens + stats.prefillTokens, decodeTokens + stats.decodeTokens,
                reusedTokens + stats.reusedTokens, prefillMs + stats.prefillMs, decodeMs + stats.decodeMs,
                contextMs + stats.contextMs, firstTokenMs ?: first,
                samplingMs + stats.samplingMs, gpuPrefillWaitMs + stats.gpuPrefillWaitMs,
                gpuDecodeWaitMs + stats.gpuDecodeWaitMs, draftProposed + stats.draftProposed,
                draftAccepted + stats.draftAccepted, maxOf(sequences, stats.sequenceTokens.size),
                sequenceTokens + stats.sequenceTokens, sequencePromptTokens + stats.sequencePromptTokens,
                copiedPrefixTokens + stats.copiedPrefixTokens, preparedPrefixMs + stats.preparedPrefixMs,
                firstTokenRunMs ?: first?.let { tokenMs -> firstTokenOffsetMs?.plus(tokenMs) })
        }
        if (detailed) stats.decodeSamples.forEach { samples.add(it) }
    }

    fun decodeSummary() = DecodeSummary.of(samples)
}

internal data class LoadMetrics(
    val ms: Double? = null,
    val metadataMs: Double? = null,
    val mapSetupMs: Double? = null,
    val repackMs: Double? = null,
    val warmupMs: Double? = null,
    val mode: String? = null,
    val mappedMiB: Double? = null,
    val repackedMiB: Double? = null,
    val extraBuffers: String? = null,
    val cacheStatus: RepackCacheStatus? = null,
    val cacheBytes: Long? = null,
    val cacheReadMs: Double? = null,
    val cacheWriteMs: Double? = null,
) {
    companion object {
        private val layout = Regex(
            """Model load: (\d+\.\d+) ms\nOpen \+ metadata: (-?\d+\.\d+) ms\nMapping \+ buffer setup: (-?\d+\.\d+) ms\n""" +
                """Weight load \+ repack: (-?\d+\.\d+) ms\nLoad mode: (auto|none|mmap|mlock|mmap\+mlock|dio|unknown); """ +
                """mapped (\d+\.\d+) MiB; repacked (\d+\.\d+) MiB\nWarmup: (\d+) ms \(disabled\)""" +
                """(?:\nCPU extra buffers: (on|off|n/a))?""" +
                """(?:\nRepack cache: (miss|hit|invalid|disabled); bytes (\d+); read (\d+\.\d+) ms; write (\d+\.\d+) ms)?""",
        )

        fun read(profile: String, loadedDuringRun: Boolean): LoadMetrics {
            val fields = layout.matchEntire(profile)?.groupValues ?: return LoadMetrics()
            fun number(index: Int) = fields[index].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            return LoadMetrics(number(1).takeIf { loadedDuringRun }, number(2), number(3), number(4),
                number(8), fields[5], number(6), number(7), fields[9].ifEmpty { null },
                RepackCacheStatus.read(fields[10]), fields[11].toLongOrNull(), number(12), number(13))
        }
    }
}

internal class ObservedSettings private constructor(private val fields: List<String>) {
    fun label(load: LoadMetrics): String = (fields + listOf(
        "mmap=${load.mode?.takeIf { it in loadModes } ?: "n/a"}",
        "mapped_MiB=${decimal(load.mappedMiB)}", "repacked_MiB=${decimal(load.repackedMiB)}",
        "extra_buffers=${load.extraBuffers?.takeIf { it == "on" || it == "off" } ?: "n/a"}",
    )).joinToString(" ")

    companion object {
        private val loadModes = setOf("auto", "none", "mmap", "mlock", "mmap+mlock", "dio", "unknown")
        private val formats = mapOf(
            "decode_threads" to Regex("[1-8]"), "prefill_threads" to Regex("[1-8]"),
            "ubatch" to Regex("[0-9]{1,4}"), "affinity" to Regex("""system|\d{1,4}(,\d{1,4}){3}"""),
            "flash" to Regex("on|off|unreported"), "pool" to Regex("resident|default"),
            "kv" to Regex("f16"), "n_ctx" to Regex("[0-9]{1,6}"),
        )

        fun read(report: String): ObservedSettings {
            val values = report.split(' ').mapNotNull { item ->
                val key = item.substringBefore('=')
                val value = item.substringAfter('=', "")
                if (formats[key]?.matches(value) == true) "$key=$value" else null
            }.distinct()
            return ObservedSettings(values)
        }
    }
}

internal enum class MeasuredBackend(val label: String) {
    CPU("CPU"), VULKAN("GPU / Vulkan"), UNAVAILABLE("n/a");

    companion object {
        fun from(status: BackendStatus?) = when (status) {
            is BackendStatus.Cpu -> CPU
            is BackendStatus.Vulkan -> VULKAN
            null -> UNAVAILABLE
        }
    }
}

internal enum class FallbackReason(val label: String) {
    UNAVAILABLE("No usable Vulkan GPU found"), INIT("Vulkan initialization failed"),
    MODEL("Vulkan model load failed"), CONTEXT("Vulkan context allocation failed"),
    PREFILL("Vulkan prompt prefill failed"), DECODE("Vulkan token decode failed"),
    OTHER("Vulkan failure (details withheld)");

    companion object {
        fun from(status: BackendStatus?): FallbackReason? = when ((status as? BackendStatus.Cpu)?.fallbackReason) {
            null -> null
            "No usable Vulkan GPU found" -> UNAVAILABLE
            "Vulkan initialization failed", "Initialization failed" -> INIT
            "Could not load GGUF. Check the file and available memory." -> MODEL
            "Could not allocate the translation context." -> CONTEXT
            "Prompt prefill failed." -> PREFILL
            "Token decoding failed.", "First decode failed" -> DECODE
            else -> OTHER
        }
    }
}

internal data class RunMetrics(
    val screen: Screen,
    val config: RunConfig,
    val backend: MeasuredBackend,
    val fallback: FallbackReason?,
    val observed: ObservedSettings,
    val load: LoadMetrics,
    val wasResident: Boolean?,
    val timings: InferenceTotals,
    val wallMs: Double,
    val frames: TranslationFrameResult?,
    val memory: RunMemory?,
    val outcome: RunOutcome,
    val image: ImageCounts? = null,
    val decode: DecodeSummary? = null,
    val thermalBefore: Int? = null,
    val thermalAfter: Int? = null,
    val ocrMs: Double? = null,
) {
    fun fields(
        detailed: Boolean, loadStages: Boolean = true, includeImageCounts: Boolean = image != null,
    ): List<Pair<String, String>> = buildList {
        add("Requested backend" to config.backend.name)
        add("Backend used" to backend.label)
        add("Fallback reason" to (fallback?.label ?: "n/a"))
        add("Requested settings" to config.settings())
        add("Used settings" to observed.label(load))
        add("Model already resident" to (wasResident?.let { if (it) "yes" else "no" } ?: "n/a"))
        add("Model state" to when {
            load.ms != null -> "cold / model loaded"
            wasResident == true -> "warm / resident"
            else -> "n/a"
        })
        val stages = load.takeIf { loadStages && it.ms != null }
        add("Load ms" to decimal(stages?.ms))
        add("Open + metadata ms" to decimal(stages?.metadataMs))
        add("Mapping + buffer setup ms" to decimal(stages?.mapSetupMs))
        add("Weight load + repack ms" to decimal(stages?.repackMs))
        add("Repack cache status" to (load.cacheStatus?.label ?: "n/a"))
        add("Repack cache bytes" to (load.cacheBytes?.toString() ?: "n/a"))
        add("Repack cache read ms" to decimal(stages?.cacheReadMs))
        add("Repack cache write ms" to decimal(stages?.cacheWriteMs))
        add("Warmup ms (disabled)" to decimal(stages?.warmupMs))
        add("Context setup ms" to decimal(timings.contextMs))
        add("Prompt tokens" to (timings.prefillTokens + timings.reusedTokens + timings.copiedPrefixTokens).toString())
        add("Prefill tokens" to timings.prefillTokens.toString())
        add("Decode tokens" to timings.decodeTokens.toString())
        add("Reused tokens" to timings.reusedTokens.toString())
        add("Draft tokens proposed" to timings.draftProposed.toString())
        add("Draft tokens accepted" to timings.draftAccepted.toString())
        add("n_seq" to timings.sequences.toString())
        add("Copied prefix tokens" to timings.copiedPrefixTokens.toString())
        add("Prompt tokens per sequence" to timings.sequencePromptTokens.joinToString(",").ifEmpty { "n/a" })
        add("Generated tokens per sequence" to timings.sequenceTokens.joinToString(",").ifEmpty { "n/a" })
        add("Prepared prefix eval ms" to decimal(timings.preparedPrefixMs))
        add("OCR wall ms" to decimal(ocrMs))
        add("Effective decode tok/s (wall)" to rate(timings.decodeTokens, wallMs))
        add("Prefill tok/s" to rate(timings.prefillTokens, timings.prefillMs))
        add("Decode tok/s" to rate(timings.decodeTokens, timings.decodeMs))
        add("First token ms (native)" to decimal(timings.firstTokenMs))
        add("First token ms (OCR-inclusive run)" to decimal(timings.firstTokenRunMs))
        add("Wall ms" to decimal(wallMs))
        add("Process RSS KiB" to (memory?.rssKiB?.toString() ?: "n/a"))
        add("Available system memory KiB" to (memory?.availableKiB?.toString() ?: "n/a"))
        add(JANK_HEADER to (frames?.label() ?: "n/a"))
        add("Frame reports" to (frames?.frames?.toString() ?: "n/a"))
        add("Dropped frame reports" to (frames?.reportsDropped?.toString() ?: "n/a"))
        add("Result" to outcome.name.lowercase(Locale.ROOT))
        if (includeImageCounts) {
            add("Image output lines" to (image?.lines?.toString() ?: "n/a"))
            add("Image lines submitted for translation" to (image?.linesSubmitted?.toString() ?: "n/a"))
            add("Image requests" to (image?.requests?.toString() ?: "n/a"))
            add("Image fallback rows" to (image?.fallbackRows?.toString() ?: "n/a"))
            add("Image kept chunks" to (image?.keptChunks?.toString() ?: "n/a"))
        }
        if (detailed) {
            add("Decode samples" to (decode?.count?.toString() ?: "n/a"))
            add("Decode mean ms" to decimal(decode?.mean))
            add("Decode p50 ms" to decimal(decode?.p50))
            add("Decode p95 ms" to decimal(decode?.p95))
            add("Decode p99 ms" to decimal(decode?.p99))
            add("Decode max ms" to decimal(decode?.max))
            add("Slowest decode steps (index:ms)" to (decode?.slowest?.joinToString(", ") {
                "${it.index + 1}:${decimal(it.value)}"
            } ?: "n/a"))
            add("Prompt eval ms" to decimal(timings.prefillMs))
            add("Decode eval ms" to decimal(timings.decodeMs))
            val detailedInference = decode != null
            add("Sampling ms" to decimal(timings.samplingMs.takeIf { detailedInference }))
            add("GPU prefill wait ms" to decimal(timings.gpuPrefillWaitMs.takeIf {
                detailedInference && backend == MeasuredBackend.VULKAN
            }))
            add("GPU decode wait ms" to decimal(timings.gpuDecodeWaitMs.takeIf {
                detailedInference && backend == MeasuredBackend.VULKAN
            }))
            add("Thermal status before" to (thermalBefore?.toString() ?: "n/a"))
            add("Thermal status after" to (thermalAfter?.toString() ?: "n/a"))
        }
    }

    fun copyText(detailed: Boolean) = buildString {
        appendLine("${screen.label} performance metrics")
        for ((key, value) in fields(detailed)) {
            if (key == JANK_HEADER) {
                appendLine(if (frames == null) "$key: n/a" else value)
                appendLine(JANK_HINT)
            } else {
                appendLine("$key: $value")
            }
        }
    }.trimEnd()
}

private fun rate(tokens: Int, ms: Double) = if (ms > 0) decimal(tokens * 1000.0 / ms) else "n/a"
internal fun decimal(value: Double?) = value?.takeIf(Double::isFinite)?.let { String.format(Locale.US, "%.2f", it) } ?: "n/a"
