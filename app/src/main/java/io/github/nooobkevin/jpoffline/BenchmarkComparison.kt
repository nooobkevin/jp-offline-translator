package io.github.nooobkevin.jpoffline

import java.util.concurrent.CancellationException

internal inline fun <Result> comparisonAttempt(
    onFailure: () -> Result,
    action: () -> Result,
): Result = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    onFailure()
}

internal enum class BenchmarkTrial(val label: String) { COLD("cold"), WARM_FIRST("warm 1/2"), WARM_SECOND("warm 2/2") }

internal data class BenchmarkStep(val config: RunConfig, val trial: BenchmarkTrial) {
    val label get() = with(config) {
        if (cpu == null) "GPU default, ${trial.label}"
        else "CPU $threads/${cpu.batchThreads} affinity ${if (cpu.bigCores) "on" else "off"}, ${trial.label}"
    }
}

internal val DEFAULT_COMPARISON_CONFIGS = buildList {
    for (threads in listOf(4, 3)) {
        for (affinity in listOf(false, true)) {
            add(RunConfig(BackendPreference.CPU, threads, CpuTuning(bigCores = affinity)))
        }
    }
    add(RunConfig(BackendPreference.GPU))
}

internal fun comparisonPlan(configs: List<RunConfig> = DEFAULT_COMPARISON_CONFIGS): List<BenchmarkStep> =
    configs.filter {
        when (it.backend) {
            BackendPreference.CPU -> it.threads in 1..8 && it.cpu != null &&
                it.cpu.batchThreads in 1..8 && it.cpu.microbatch in listOf(128, 256, 512) &&
                (!it.cpu.bigCores || maxOf(it.threads, it.cpu.batchThreads) <= 4)
            BackendPreference.GPU -> it.cpu == null && it.threads == 4
        }
    }.flatMap { config -> BenchmarkTrial.entries.map { BenchmarkStep(config, it) } }

internal fun runComparisonPlan(
    plan: List<BenchmarkStep>,
    checkCancelled: () -> Unit,
    perform: (BenchmarkStep) -> Unit,
    restore: () -> Unit,
) {
    try {
        for (step in plan) {
            checkCancelled()
            perform(step)
            checkCancelled()
        }
    } finally {
        restore()
    }
}

internal data class ComparisonRow(val device: DeviceInfo, val step: BenchmarkStep, val metrics: RunMetrics) {
    fun fields(detailed: Boolean): List<Pair<String, String>> =
        listOf("Device" to device.label(), "Config" to step.label, "Trial" to step.trial.label) +
            metrics.fields(detailed, loadStages = step.trial == BenchmarkTrial.COLD)
}

internal data class ComparisonResult(val rows: List<ComparisonRow>, val detailed: Boolean) {
    fun copyText() = buildString {
        if (rows.isEmpty()) return@buildString
        appendLine("# $JANK_HINT")
        appendLine(rows.first().fields(detailed).joinToString("\t") { it.first })
        rows.forEach { row -> appendLine(row.fields(detailed).joinToString("\t") { it.second }) }
    }.trimEnd()
}
