package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun syntheticMetrics(
    screen: Screen = Screen.Image,
    config: RunConfig = DEFAULT_COMPARISON_CONFIGS.first(),
    resident: Boolean = false,
) = RunMetrics(
    screen, config, MeasuredBackend.CPU, null,
    ObservedSettings.read("decode_threads=4 prefill_threads=4 ubatch=256 pool=resident affinity=system flash=on kv=f16 n_ctx=2048"),
    LoadMetrics(if (resident) null else 6400.0, 100.0, 300.0, 6000.0, 0.0, "mmap", 1024.0, 220.0),
    resident, InferenceTotals(120, 40, 12, 1000.0, 1600.0, 36.0, 1050.0, 18.0),
    9100.0, TranslationFrameResult(120, 3, 0), RunMemory(960000, 2100000), RunOutcome.OK,
    if (screen == Screen.Image) ImageCounts(12, 2, 1, 1) else null,
    DecodeSummary.of(List(39) { 40.0 } + 115.0), 0, 1,
)

class PerformanceMetricsTest {
    @Test fun optionsStartOffAndOffHidesTheStructuredRecord() {
        val initial = TranslatorState(lastMetrics = syntheticMetrics())
        assertFalse(initial.metricsOptions.enabled)
        assertFalse(initial.metricsOptions.detailed)
        assertNull(initial.visibleMetrics)
        assertEquals(initial.lastMetrics, initial.copy(metricsOptions = MetricsOptions(enabled = true)).visibleMetrics)
        assertNull(initial.copy(metricsOptions = MetricsOptions(detailed = true)).visibleMetrics)
    }

    @Test fun imageCopyIncludesMeasurementsButNoPrivateTextOrUncheckedNativeStrings() {
        val privateSource = "東京都・架空の住所"
        val privateOcr = "架空のカード 0000-1111-2222-3333"
        val privateTranslation = "Synthetic private result"
        val privatePath = "content://private/receipt.jpg"
        val fake = syntheticMetrics().copy(
            observed = ObservedSettings.read("decode_threads=4 affinity=$privatePath flash=on kv=f16 file=$privatePath"),
            fallback = FallbackReason.from(BackendStatus.Cpu("File $privatePath could not open")),
        )
        val model = TranslatorState(source = privateSource, ocrText = privateOcr, imageOutput = privateTranslation,
            metricsOptions = MetricsOptions(enabled = true, detailed = true), lastMetrics = fake)
        val copy = checkNotNull(model.visibleMetrics).copyText(model.metricsOptions.detailed)
        listOf(privateSource, privateOcr, privateTranslation, privatePath, "0000-1111-2222-3333").forEach {
            assertFalse(copy.contains(it))
        }
        listOf("Requested settings: decode=4 prefill=4", "Used settings: decode_threads=4",
            "Backend used: CPU", "Fallback reason: Vulkan failure (details withheld)",
            "Prompt tokens: 132", "Decode tokens: 40", "Reused tokens: 12", "Prefill tok/s: 120.00",
            "Decode tok/s: 25.00", "Image requests: 2", "Decode p95 ms: 40.00",
            "畫面卡頓（錯過 3 幀）\n$JANK_HINT").forEach { assertTrue(it, copy.contains(it)) }
        assertFalse(fake.copyText(detailed = false).contains("Decode p95 ms"))
    }

    @Test fun distributionUsesNearestRanksAndOnlyIndicesForSlowSteps() {
        val summary = checkNotNull(DecodeSummary.of((1..100).reversed().map(Int::toDouble)))
        assertEquals(100, summary.count)
        assertEquals(50.5, summary.mean, 0.0)
        assertEquals(50.0, summary.p50, 0.0)
        assertEquals(95.0, summary.p95, 0.0)
        assertEquals(99.0, summary.p99, 0.0)
        assertEquals(100.0, summary.max, 0.0)
        assertEquals(listOf(0, 1, 2, 3, 4), summary.slowest.map { it.index })
        assertNull(DecodeSummary.of(emptyList()))
    }

    @Test fun nativeLoadProfileKeepsOnlyKnownMeasurements() {
        val profile = "Model load: 6400.0 ms\nOpen + metadata: 100.0 ms\nMapping + buffer setup: -1.0 ms\n" +
            "Weight load + repack: 6000.0 ms\nLoad mode: mmap; mapped 1024.00 MiB; repacked 220.00 MiB\nWarmup: 0 ms (disabled)\n" +
            "CPU extra buffers: off"
        val cold = LoadMetrics.read(profile, true)
        assertEquals(LoadMetrics(6400.0, 100.0, null, 6000.0, 0.0, "mmap", 1024.0, 220.0, "off"), cold)
        assertEquals(cold.copy(ms = null), LoadMetrics.read(profile, false))
        assertEquals(LoadMetrics(), LoadMetrics.read(profile.replace("mmap", "file:///private.txt"), true))
    }

    @Test fun collectorAddsNativeTotalsFromMultipleRequests() {
        val collector = MetricsCollector(detailed = true)
        val request = InferenceStats(0.0, 0.0, 0.0, false, 4, 2, 10.0, 12.0, 1, 8.0, 14.0, 1.0, 3.0, 5.0,
            doubleArrayOf(4.0, 8.0), draftProposed = 3, draftAccepted = 1)
        collector.add(request)
        collector.add(request.copy(firstTokenMs = 25.0))
        assertEquals(InferenceTotals(8, 4, 2, 20.0, 24.0, 16.0, 14.0, 2.0, 6.0, 10.0, 6, 2, 1,
            listOf(2, 2), listOf(5, 5)),
            collector.totals)
        val fields = syntheticMetrics().copy(timings = collector.totals).fields(detailed = true).toMap()
        assertEquals("6", fields["Draft tokens proposed"])
        assertEquals("2", fields["Draft tokens accepted"])
        assertEquals("1", fields["n_seq"])
        assertEquals(4, collector.decodeSummary()?.count)
    }

    @Test fun lineBatchMetricsCountCopiedPrefixAndDoNotConfuseBatchWidthWithTotalLines() {
        val collector = MetricsCollector(detailed = true)
        collector.startNs = 1_000_000
        collector.markFirstTokenOffset(13_000_000)
        val batch = InferenceStats(0.0, 0.0, 0.0, false, 24, 4, 10.0, 12.0, 0, 0.0, 5.0, 1.0, 0.0, 0.0,
            doubleArrayOf(4.0, 8.0), sequenceTokens = listOf(2, 0, 2), sequencePromptTokens = listOf(12, 12, 12),
            copiedPrefixTokens = 12, preparedPrefixMs = 3.0)
        collector.add(batch)
        collector.add(batch.copy(prefillTokens = 7, decodeTokens = 1, sequenceTokens = listOf(1), copiedPrefixTokens = 0,
            sequencePromptTokens = listOf(7), preparedPrefixMs = 0.0))
        val fields = syntheticMetrics().copy(timings = collector.totals, ocrMs = 11.0).fields(detailed = true).toMap()
        assertEquals("3", fields["n_seq"])
        assertEquals("43", fields["Prompt tokens"])
        assertEquals("12", fields["Copied prefix tokens"])
        assertEquals("2,0,2,1", fields["Generated tokens per sequence"])
        assertEquals("12,12,12,7", fields["Prompt tokens per sequence"])
        assertEquals("3.00", fields["Prepared prefix eval ms"])
        assertEquals("11.00", fields["OCR wall ms"])
        assertEquals("5.00", fields["First token ms (native)"])
        assertEquals("17.00", fields["First token ms (OCR-inclusive run)"])
    }
}
