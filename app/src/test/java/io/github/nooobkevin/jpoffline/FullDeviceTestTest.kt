package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class FullDeviceTestTest {
    private val previous = DeviceTestSettings(
        RunConfig(BackendPreference.GPU, 5, CpuTuning(batchThreads = 6, microbatch = 512,
            residentPool = false, bigCores = false, flashAuto = false, extraBuffers = false)),
        MetricsOptions(enabled = false, detailed = true),
    )
    private val plan = fullDeviceTestPlan(true, previous.config)

    @Test fun exactImageThenBenchmarkMatrix() {
        val imageCpu = RunConfig(BackendPreference.CPU, 5, previous.config.tuning.copy(extraBuffers = true))
        val imageGpu = RunConfig(BackendPreference.GPU)
        val off = RunConfig(BackendPreference.CPU, 3, CpuTuning(batchThreads = 4, microbatch = 256,
            residentPool = true, bigCores = true, flashAuto = true, extraBuffers = false))
        val on = off.copy(cpu = off.tuning.copy(extraBuffers = true))
        val cold = BenchmarkTrial.COLD
        val warmFirst = BenchmarkTrial.WARM_FIRST
        val warmSecond = BenchmarkTrial.WARM_SECOND
        val image = DeviceTestScope.IMAGE
        val bench = DeviceTestScope.BENCHMARK
        assertEquals(listOf(
            FullDeviceTestStep(1, image, imageCpu, cold, DeviceTestCacheTrial.OPEN),
            FullDeviceTestStep(2, image, imageCpu, warmFirst),
            FullDeviceTestStep(3, image, imageCpu, cold, DeviceTestCacheTrial.REOPEN),
            FullDeviceTestStep(4, image, imageCpu, cold, DeviceTestCacheTrial.REOPEN_OVERLAP),
            FullDeviceTestStep(5, image, imageCpu.copy(warmMode = WarmMode.NO_PREFIX), warmFirst),
            FullDeviceTestStep(6, image, imageCpu.copy(warmMode = WarmMode.DRAFT), warmFirst),
            FullDeviceTestStep(7, image, imageCpu.copy(warmMode = WarmMode.DRAFT), warmSecond),
            FullDeviceTestStep(8, image, imageGpu, cold),
            FullDeviceTestStep(9, image, imageGpu, warmFirst),
            FullDeviceTestStep(10, bench, off, cold),
            FullDeviceTestStep(11, bench, off, warmFirst),
            FullDeviceTestStep(12, bench, off, warmSecond),
            FullDeviceTestStep(13, bench, on, cold, DeviceTestCacheTrial.OPEN),
            FullDeviceTestStep(14, bench, on, cold, DeviceTestCacheTrial.REOPEN),
            FullDeviceTestStep(15, bench, on, cold, DeviceTestCacheTrial.REOPEN_OVERLAP),
            FullDeviceTestStep(16, bench, on, warmFirst),
            FullDeviceTestStep(17, bench, on, warmSecond),
        ) + ImageInference.entries.drop(1).mapIndexed { index, variant ->
            val cpu = when (variant) {
                ImageInference.LINE_COPY_WIDE -> imageCpu.copy(threads = 3,
                    cpu = CpuTuning(batchThreads = 4, microbatch = 512, residentPool = false, bigCores = true))
                ImageInference.LINE_COPY_WIDE_SYSTEM -> imageCpu.copy(threads = 4,
                    cpu = CpuTuning(batchThreads = 6, microbatch = 512, residentPool = false, bigCores = false))
                else -> imageCpu
            }
            FullDeviceTestStep(18 + index, image, cpu.copy(imageInference = variant, warmMode = WarmMode.NO_PREFIX), warmFirst)
        }, plan)
        assertEquals(listOf(1, 3, 4, 8, 10, 13, 14, 15), plan.filter { it.reload }.map { it.index })
        assertEquals(listOf(4, 15), plan.filter { it.cacheTrial?.overlap == true }.map { it.index })
    }

    @Test fun missingPhotoRefusesToStartRatherThanRunningBenchmarkAlone() {
        assertTrue(fullDeviceTestPlan(false, previous.config).isEmpty())
        val missing = prepareFullDeviceTest(false, false, previous.config)
        assertTrue(missing.isFailure)
        assertEquals("Pick a photo on the Image tab before running the full test.", missing.exceptionOrNull()?.message)
        assertTrue(prepareFullDeviceTest(true, false, previous.config).isFailure)
        assertEquals(plan, prepareFullDeviceTest(true, true, previous.config).getOrThrow())
    }

    @Test fun restoresSettingsAndReloadsPreviousBackendAfterAllTrials() {
        assertRestoration(cancelAfter = null)
    }

    @Test fun cancellationStopsFurtherTrialsAndRestoresSettingsAndBackend() {
        assertRestoration(cancelAfter = 3)
    }

    private fun assertRestoration(cancelAfter: Int?) {
        val performed = mutableListOf<Int>()
        val restored = mutableListOf<RunConfig>()
        var current = previous
        val run = {
            runFullDeviceTest(plan, previous, checkCancelled = {
                if (performed.size == cancelAfter) throw CancellationException()
            }, applySettings = { current = it }, perform = { step, options ->
                assertEquals(DeviceTestSettings(step.config, MetricsOptions(enabled = true, detailed = true)), current)
                assertEquals(current.metrics, options)
                performed += step.index
            }, restoreBackend = { config ->
                assertEquals(previous, current)
                restored += config
            })
        }
        if (cancelAfter == null) run() else assertThrows(CancellationException::class.java) { run() }
        assertEquals((1..(cancelAfter ?: plan.size)).toList(), performed)
        assertEquals(previous, current)
        assertEquals(listOf(previous.config), restored)
    }

    @Test fun tsvHasRectangularPrivacySafeRowsIncludingFallback() {
        val fakeOcr = "Synthetic private OCR"
        val fakeTranslation = "Synthetic private translation"
        val fakePath = "content://test/photo.jpg"
        val result = FullDeviceTestResult(DeviceInfo("Example", "Test phone"), plan.map { step ->
            val metrics = syntheticMetrics(step.scope.screen, step.config, resident = !step.reload)
            FullDeviceTestRow(step, when (step.index) {
                1 -> metrics.copy(load = metrics.load.copy(mode = fakePath, extraBuffers = fakeOcr,
                    cacheStatus = RepackCacheStatus.MISS, cacheBytes = 1200000000),
                    observed = ObservedSettings.read("note=$fakeTranslation file=$fakePath"))
                3, 4 -> metrics.copy(load = metrics.load.copy(cacheStatus = RepackCacheStatus.HIT,
                    cacheBytes = 1200000000, cacheReadMs = 501.0))
                8 -> metrics.copy(backend = MeasuredBackend.VULKAN,
                    timings = metrics.timings.copy(gpuPrefillWaitMs = 800.0, gpuDecodeWaitMs = 400.0))
                9 -> metrics.copy(fallback = FallbackReason.from(BackendStatus.Cpu("Unexpected $fakePath $fakeOcr")),
                    outcome = RunOutcome.ERROR, image = null)
                13 -> metrics.copy(load = metrics.load.copy(cacheStatus = RepackCacheStatus.MISS))
                14, 15 -> metrics.copy(load = metrics.load.copy(cacheStatus = RepackCacheStatus.HIT))
                else -> metrics
            })
        })
        val fakeRow = TranslatorState(ocrText = fakeOcr, imageOutput = fakeTranslation, fullDeviceTest = result)
        val block = checkNotNull(fakeRow.fullDeviceTest).copyText()
        listOf(fakeOcr, fakeTranslation, fakePath).forEach { assertFalse(block.contains(it)) }
        assertTrue(block.startsWith("# $FULL_DEVICE_TEST_NOTES"))
        val table = block.lineSequence().filterNot { it.startsWith("#") }.map { it.split('\t') }.toList()
        val headers = table.first()
        val rows = table.drop(1)
        assertEquals(24, rows.size)
        assertTrue(rows.all { it.size == headers.size })
        listOf("Step index", "scope", "Requested CPU repack", "CPU extra buffers used", "Mapped MiB", "Repacked MiB",
            "Wall ms", "First token ms (native)", "GPU prefill wait ms", "GPU decode wait ms", "Decode p50 ms",
            "Decode p95 ms", "Decode p99 ms", "Thermal status before", "Thermal status after", JANK_HEADER,
            "Backend used", "Fallback reason", "Image output lines", "Prompt tokens", "Decode tok/s",
            "Load ms", "Process RSS KiB").forEach { assertTrue(it, it in headers) }
        fun cell(step: Int, column: String) = rows[step - 1][headers.indexOf(column)]
        assertEquals("fresh open (cache miss)", cell(1, "Trial"))
        assertEquals("fresh reopen (cache hit)", cell(3, "Trial"))
        assertEquals("hit", cell(3, "Repack cache status"))
        assertEquals("1200000000", cell(3, "Repack cache bytes"))
        assertEquals("501.00", cell(3, "Repack cache read ms"))
        assertEquals("warm whole page prefix-on draft-off", cell(2, "Trial"))
        assertEquals("warm whole page prefix-off draft-off", cell(5, "Trial"))
        assertEquals("warm prefix-on draft-on (experimental) first", cell(6, "Trial"))
        assertEquals("warm prefix-on draft-on (experimental) repeat", cell(7, "Trial"))
        assertEquals("image", cell(9, "scope"))
        assertEquals("GPU", cell(9, "Requested backend"))
        assertEquals("CPU", cell(9, "Backend used"))
        assertEquals("Vulkan failure (details withheld)", cell(9, "Fallback reason"))
        assertEquals("error", cell(9, "Result"))
        assertEquals("n/a", cell(9, "Image output lines"))
        assertEquals("800.00", cell(8, "GPU prefill wait ms"))
        assertEquals("400.00", cell(8, "GPU decode wait ms"))
        assertEquals("benchmark", cell(10, "scope"))
        assertEquals("cold", cell(10, "Trial"))
        assertEquals("off", cell(12, "Requested CPU repack"))
        assertEquals("on", cell(13, "Requested CPU repack"))
        assertEquals("fresh open (cache miss)", cell(13, "Trial"))
        assertEquals("fresh reopen (cache hit)", cell(14, "Trial"))
        assertEquals("fresh reopen, verification overlap (experimental) (cache hit)", cell(4, "Trial"))
        assertEquals(cell(4, "Trial"), cell(15, "Trial"))
        assertEquals("miss", cell(13, "Repack cache status"))
        assertEquals("hit", cell(14, "Repack cache status"))
        assertEquals("畫面卡頓（錯過 3 幀）", cell(17, JANK_HEADER))
        for (index in 10..17) {
            assertTrue(cell(index, "Requested settings").startsWith(
                "decode=3 prefill=4 ubatch=256 affinity=big cores flash=auto mmap=auto pool=resident"))
        }
    }

    @Test fun unexpectedCacheStatusDoesNotMasqueradeAsAHit() {
        val step = plan.single { it.scope == DeviceTestScope.BENCHMARK && it.cacheTrial == DeviceTestCacheTrial.REOPEN }
        val metrics = syntheticMetrics(step.scope.screen, step.config, resident = false)
        for ((status, label) in listOf(RepackCacheStatus.INVALID to "invalid", null to "unavailable")) {
            val row = FullDeviceTestRow(step, metrics.copy(load = metrics.load.copy(cacheStatus = status)))
            assertEquals("fresh reopen (expected cache hit; observed $label)", row.fields().toMap()["Trial"])
        }
    }
}
