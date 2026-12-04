package io.github.nooobkevin.jpoffline

internal const val FULL_DEVICE_TEST_LABEL = "一鍵完整測試"
internal const val FULL_DEVICE_TEST_NOTES =
    "Benchmark repack Off first, then On. Reload does not clear Android’s filesystem cache; On-after-Off is not disk-cold."

internal enum class DeviceTestScope(val key: String, val screen: Screen) {
    IMAGE("image", Screen.Image), BENCHMARK("benchmark", Screen.Benchmark),
}

internal data class FullDeviceTestStep(
    val index: Int,
    val scope: DeviceTestScope,
    val config: RunConfig,
    val trial: BenchmarkTrial,
) {
    val reload get() = trial == BenchmarkTrial.COLD
    val trialLabel get() = if (scope == DeviceTestScope.IMAGE && !reload) "warm 1/1" else trial.label
    val label get() = "${scope.screen.label} ${config.backend.name}" +
        (if (config.backend == BackendPreference.CPU) " repack-${if (config.extraCpuBuffers) "on" else "off"}" else "") +
        " $trialLabel"
}

internal fun fullDeviceTestPlan(hasPhoto: Boolean, current: RunConfig): List<FullDeviceTestStep> {
    if (!hasPhoto) return emptyList()
    val imageCpu = RunConfig(BackendPreference.CPU, current.threads, current.tuning.copy(extraBuffers = true))
    val benchmarkCpu = CpuTuning(batchThreads = 4, microbatch = 256, residentPool = true,
        bigCores = true, flashAuto = true, extraBuffers = false)
    return buildList {
        fun addSeries(scope: DeviceTestScope, config: RunConfig, trials: Int) {
            for (trial in BenchmarkTrial.entries.take(trials)) {
                add(FullDeviceTestStep(size + 1, scope, config, trial))
            }
        }
        addSeries(DeviceTestScope.IMAGE, imageCpu, 2)
        addSeries(DeviceTestScope.IMAGE, RunConfig(BackendPreference.GPU), 2)
        addSeries(DeviceTestScope.BENCHMARK, RunConfig(BackendPreference.CPU, 3, benchmarkCpu), 3)
        addSeries(DeviceTestScope.BENCHMARK, RunConfig(BackendPreference.CPU, 3, benchmarkCpu.copy(extraBuffers = true)), 3)
    }
}

internal fun prepareFullDeviceTest(
    hasPhoto: Boolean, hasRecognizedLines: Boolean, current: RunConfig,
): Result<List<FullDeviceTestStep>> {
    val plan = fullDeviceTestPlan(hasPhoto, current)
    return when {
        plan.isEmpty() -> Result.failure(IllegalStateException("Pick a photo on the Image tab before running the full test."))
        !hasRecognizedLines -> Result.failure(IllegalStateException("Pick a photo with recognizable text on the Image tab."))
        else -> Result.success(plan)
    }
}

internal data class DeviceTestSettings(val config: RunConfig, val metrics: MetricsOptions)

internal fun runFullDeviceTest(
    plan: List<FullDeviceTestStep>,
    previous: DeviceTestSettings,
    checkCancelled: () -> Unit,
    applySettings: (DeviceTestSettings) -> Unit,
    perform: (FullDeviceTestStep, MetricsOptions) -> Unit,
    restoreBackend: (RunConfig) -> Unit,
) {
    val forcedMetrics = MetricsOptions(enabled = true, detailed = true)
    runComparisonPlan(plan, checkCancelled, perform = { step ->
        applySettings(DeviceTestSettings(step.config, forcedMetrics))
        perform(step, forcedMetrics)
    }, restore = {
        applySettings(previous)
        restoreBackend(previous.config)
    })
}

internal data class FullDeviceTestRow(val step: FullDeviceTestStep, val metrics: RunMetrics) {
    fun fields(): List<Pair<String, String>> = listOf(
        "Step index" to step.index.toString(),
        "scope" to step.scope.key,
        "Config" to step.label,
        "Trial" to step.trialLabel,
        "Requested CPU repack" to if (step.config.backend == BackendPreference.GPU) "n/a"
            else if (step.config.extraCpuBuffers) "on" else "off",
        "CPU extra buffers used" to (metrics.load.extraBuffers?.takeIf { it == "on" || it == "off" } ?: "n/a"),
        "Mapped MiB" to decimal(metrics.load.mappedMiB),
        "Repacked MiB" to decimal(metrics.load.repackedMiB),
    ) + metrics.fields(detailed = true, includeImageCounts = true)
}

internal data class FullDeviceTestResult(val device: DeviceInfo, val rows: List<FullDeviceTestRow>) {
    fun copyText() = buildString {
        if (rows.isEmpty()) return@buildString
        appendLine("# $FULL_DEVICE_TEST_NOTES")
        appendLine("# $JANK_HINT")
        appendLine("Device\t" + rows.first().fields().joinToString("\t") { it.first })
        val deviceLabel = device.label()
        rows.forEach { row -> appendLine("$deviceLabel\t" + row.fields().joinToString("\t") { it.second }) }
    }.trimEnd()
}
