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
            FullDeviceTestStep(4, image, imageGpu, cold),
            FullDeviceTestStep(5, image, imageGpu, warmFirst),
            FullDeviceTestStep(6, bench, off, cold),
            FullDeviceTestStep(7, bench, off, warmFirst),
            FullDeviceTestStep(8, bench, off, warmSecond),
            FullDeviceTestStep(9, bench, on, cold),
            FullDeviceTestStep(10, bench, on, warmFirst),
            FullDeviceTestStep(11, bench, on, warmSecond),
        ), plan)
        assertEquals(listOf(1, 3, 4, 6, 9), plan.filter { it.reload }.map { it.index })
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

    @Test fun tsvHasElevenRectangularPrivacySafeRowsIncludingFallback() {
        val fakeOcr = "Synthetic private OCR"
        val fakeTranslation = "Synthetic private translation"
        val fakePath = "content://test/photo.jpg"
        val result = FullDeviceTestResult(DeviceInfo("Example", "Test phone"), plan.map { step ->
            val metrics = syntheticMetrics(step.scope.screen, step.config, resident = !step.reload)
            FullDeviceTestRow(step, when (step.index) {
                1 -> metrics.copy(load = metrics.load.copy(mode = fakePath, extraBuffers = fakeOcr,
                    cacheStatus = RepackCacheStatus.MISS, cacheBytes = 1200000000),
                    observed = ObservedSettings.read("note=$fakeTranslation file=$fakePath"))
                3 -> metrics.copy(load = metrics.load.copy(cacheStatus = RepackCacheStatus.HIT,
                    cacheBytes = 1200000000, cacheReadMs = 501.0))
                4 -> metrics.copy(backend = MeasuredBackend.VULKAN,
                    timings = metrics.timings.copy(gpuPrefillWaitMs = 800.0, gpuDecodeWaitMs = 400.0))
                5 -> metrics.copy(fallback = FallbackReason.from(BackendStatus.Cpu("Unexpected $fakePath $fakeOcr")),
                    outcome = RunOutcome.ERROR, image = null)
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
        assertEquals(11, rows.size)
        assertTrue(rows.all { it.size == headers.size })
        listOf("Step index", "scope", "Requested CPU repack", "CPU extra buffers used", "Mapped MiB", "Repacked MiB",
            "Wall ms", "First token ms (native)", "GPU prefill wait ms", "GPU decode wait ms", "Decode p50 ms",
            "Decode p95 ms", "Decode p99 ms", "Thermal status before", "Thermal status after", JANK_HEADER,
            "Backend used", "Fallback reason", "Image output lines", "Prompt tokens", "Decode tok/s",
            "Load ms", "Process RSS KiB").forEach { assertTrue(it, it in headers) }
        fun cell(step: Int, column: String) = rows[step - 1][headers.indexOf(column)]
        assertEquals("first open (cache miss)", cell(1, "Trial"))
        assertEquals("model re-open (cache hit)", cell(3, "Trial"))
        assertEquals("hit", cell(3, "Repack cache status"))
        assertEquals("1200000000", cell(3, "Repack cache bytes"))
        assertEquals("501.00", cell(3, "Repack cache read ms"))
        assertEquals("image", cell(5, "scope"))
        assertEquals("GPU", cell(5, "Requested backend"))
        assertEquals("CPU", cell(5, "Backend used"))
        assertEquals("Vulkan failure (details withheld)", cell(5, "Fallback reason"))
        assertEquals("error", cell(5, "Result"))
        assertEquals("n/a", cell(5, "Image output lines"))
        assertEquals("800.00", cell(4, "GPU prefill wait ms"))
        assertEquals("400.00", cell(4, "GPU decode wait ms"))
        assertEquals("benchmark", cell(6, "scope"))
        assertEquals("off", cell(8, "Requested CPU repack"))
        assertEquals("on", cell(9, "Requested CPU repack"))
        assertEquals("畫面卡頓（錯過 3 幀）", cell(11, JANK_HEADER))
        for (index in 6..11) {
            assertTrue(cell(index, "Requested settings").startsWith(
                "decode=3 prefill=4 ubatch=256 affinity=big cores flash=auto mmap=auto pool=resident"))
        }
    }
}
