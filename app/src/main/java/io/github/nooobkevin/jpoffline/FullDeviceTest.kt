package io.github.nooobkevin.jpoffline

internal const val FULL_DEVICE_TEST_LABEL = "一鍵完整測試"
internal const val FULL_DEVICE_TEST_NOTES =
    "Image and Benchmark each start with an empty test-only packed cache, then reopen with it kept. " +
        "The overlap row verifies the same full checksum alongside metadata parsing. " +
        "Check the observed cache status; a reload does not clear Android’s filesystem cache. " +
        "Warm image speed experiments compare prefix reuse, drafting and independent lines (no page context). " +
        "Only the last two rows include OCR; compare them to isolate overlap. " +
        "Benchmark repack Off runs before On; On-after-Off is not disk-cold."

internal enum class DeviceTestScope(val key: String, val screen: Screen) {
    IMAGE("image", Screen.Image), BENCHMARK("benchmark", Screen.Benchmark),
}

internal enum class DeviceTestCacheTrial(
    val label: String, val expected: RepackCacheStatus, val overlap: Boolean = false,
) {
    OPEN("fresh open", RepackCacheStatus.MISS),
    REOPEN("fresh reopen", RepackCacheStatus.HIT),
    REOPEN_OVERLAP("fresh reopen, verification overlap (experimental)", RepackCacheStatus.HIT, overlap = true),
}

internal data class FullDeviceTestStep(
    val index: Int,
    val scope: DeviceTestScope,
    val config: RunConfig,
    val trial: BenchmarkTrial,
    val cacheTrial: DeviceTestCacheTrial? = null,
) {
    val reload get() = trial == BenchmarkTrial.COLD
    val trialLabel get() = cacheTrial?.let { "${it.label} (expect cache ${it.expected.label})" } ?: when {
        scope != DeviceTestScope.IMAGE || reload -> trial.label
        config.backend != BackendPreference.CPU -> "warm 1/1"
        config.imageInference != ImageInference.PAGE -> "warm ${config.imageInference.label} (experimental)"
        config.warmMode == WarmMode.DRAFT -> "warm ${config.warmMode.label} ${if (trial == BenchmarkTrial.WARM_FIRST) "first" else "repeat"}"
        else -> "warm whole page ${config.warmMode.label}"
    }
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
        add(FullDeviceTestStep(1, DeviceTestScope.IMAGE, imageCpu, BenchmarkTrial.COLD, DeviceTestCacheTrial.OPEN))
        add(FullDeviceTestStep(2, DeviceTestScope.IMAGE, imageCpu, BenchmarkTrial.WARM_FIRST))
        add(FullDeviceTestStep(3, DeviceTestScope.IMAGE, imageCpu, BenchmarkTrial.COLD, DeviceTestCacheTrial.REOPEN))
        add(FullDeviceTestStep(4, DeviceTestScope.IMAGE, imageCpu, BenchmarkTrial.COLD, DeviceTestCacheTrial.REOPEN_OVERLAP))
        add(FullDeviceTestStep(size + 1, DeviceTestScope.IMAGE, imageCpu.copy(warmMode = WarmMode.NO_PREFIX), BenchmarkTrial.WARM_FIRST))
        val draft = imageCpu.copy(warmMode = WarmMode.DRAFT)
        add(FullDeviceTestStep(size + 1, DeviceTestScope.IMAGE, draft, BenchmarkTrial.WARM_FIRST))
        add(FullDeviceTestStep(size + 1, DeviceTestScope.IMAGE, draft, BenchmarkTrial.WARM_SECOND))
        addSeries(DeviceTestScope.IMAGE, RunConfig(BackendPreference.GPU), 2)
        addSeries(DeviceTestScope.BENCHMARK, RunConfig(BackendPreference.CPU, 3, benchmarkCpu), 3)
        val benchmarkOn = RunConfig(BackendPreference.CPU, 3, benchmarkCpu.copy(extraBuffers = true))
        add(FullDeviceTestStep(size + 1, DeviceTestScope.BENCHMARK, benchmarkOn, BenchmarkTrial.COLD, DeviceTestCacheTrial.OPEN))
        add(FullDeviceTestStep(size + 1, DeviceTestScope.BENCHMARK, benchmarkOn, BenchmarkTrial.COLD, DeviceTestCacheTrial.REOPEN))
        add(FullDeviceTestStep(size + 1, DeviceTestScope.BENCHMARK, benchmarkOn, BenchmarkTrial.COLD, DeviceTestCacheTrial.REOPEN_OVERLAP))
        for (trial in BenchmarkTrial.entries.drop(1)) {
            add(FullDeviceTestStep(size + 1, DeviceTestScope.BENCHMARK, benchmarkOn, trial))
        }
        for (variant in ImageInference.entries.drop(1)) {
            val wide = imageCpu.tuning.copy(microbatch = 512, residentPool = false, flashAuto = true)
            val cpu = when (variant) {
                ImageInference.LINE_COPY_WIDE -> imageCpu.copy(threads = 3,
                    cpu = wide.copy(batchThreads = 4, bigCores = true))
                ImageInference.LINE_COPY_WIDE_SYSTEM -> imageCpu.copy(threads = 4,
                    cpu = wide.copy(batchThreads = 6, bigCores = false))
                else -> imageCpu
            }
            add(FullDeviceTestStep(size + 1, DeviceTestScope.IMAGE,
                cpu.copy(imageInference = variant, warmMode = WarmMode.NO_PREFIX),
                BenchmarkTrial.WARM_FIRST))
        }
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

internal inline fun runFullDeviceTest(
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
    private fun observedTrial(): String {
        val cache = step.cacheTrial ?: return step.trialLabel
        val status = metrics.load.cacheStatus
        val observed = status?.label ?: "unavailable"
        return if (status == cache.expected) "${cache.label} (cache $observed)"
            else "${cache.label} (expected cache ${cache.expected.label}; observed $observed)"
    }

    fun fields(): List<Pair<String, String>> = listOf(
        "Step index" to step.index.toString(),
        "scope" to step.scope.key,
        "Config" to step.label,
        "Trial" to observedTrial(),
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
