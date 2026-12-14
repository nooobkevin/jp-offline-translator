package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class BenchmarkComparisonTest {
    @Test fun matrixHasFifteenOrderedTrialsAndSkipsIllegalConfigs() {
        val defaults = DEFAULT_COMPARISON_CONFIGS
        val extra = listOf(
            RunConfig(BackendPreference.GPU, cpu = CpuTuning(bigCores = true)),
            RunConfig(BackendPreference.CPU, 5, CpuTuning(bigCores = true)),
            RunConfig(BackendPreference.CPU, 4, CpuTuning(microbatch = 200)),
        )
        assertEquals(listOf(4 to false, 4 to true, 3 to false, 3 to true), defaults.take(4).map { it.threads to it.cpu?.bigCores })
        assertTrue(defaults.take(4).all { it.cpu?.batchThreads == 4 && it.cpu.microbatch == 256 })
        assertEquals(RunConfig(BackendPreference.GPU), defaults.last())
        assertEquals(defaults.flatMap { config -> BenchmarkTrial.entries.map { BenchmarkStep(config, it) } },
            comparisonPlan(defaults + extra))
        assertEquals(15, comparisonPlan().size)
    }

    @Test fun fullSweepRestoresAfterItsLastTrial() {
        val previous = RunConfig(BackendPreference.GPU, 7, CpuTuning(microbatch = 512))
        var current = previous
        val plan = comparisonPlan()
        val trials = mutableListOf<BenchmarkStep>()
        var restores = 0
        runComparisonPlan(plan, {}, { step ->
            trials += step
            current = step.config
        }, {
            assertEquals(plan, trials)
            current = previous
            restores++
        })
        assertSame(previous, current)
        assertEquals(1, restores)
    }

    @Test fun cancelledSweepNeverStartsFurtherTrialsAndStillRestores() {
        val previous = RunConfig(BackendPreference.CPU, 6, CpuTuning(flashAuto = false))
        var current = previous
        val plan = comparisonPlan()
        val trials = mutableListOf<BenchmarkStep>()
        var restores = 0
        assertThrows(CancellationException::class.java) {
            runComparisonPlan(plan, {
                if (trials.size == 2) throw CancellationException()
            }, { step ->
                trials += step
                current = step.config
            }, {
                current = previous
                restores++
            })
        }
        assertEquals(plan.take(2), trials)
        assertSame(previous, current)
        assertEquals(1, restores)
    }

    @Test fun detailedFormatterShowsTrialMetricsButNeverPrivateInputsOrOutput() {
        val fakeInputs = listOf("架空のプロンプト", "個人情報のOCR 0000-0000", "Private fake address")
        val fakeOutput = "Private Japanese benchmark translation"
        val plan = comparisonPlan()
        val rows = plan.take(2).map { step ->
            val fakeRun = fakeInputs to fakeOutput
            val metrics = syntheticMetrics(Screen.Benchmark, step.config, step.trial != BenchmarkTrial.COLD)
            val outcome = if (fakeRun.second.isBlank()) RunOutcome.EMPTY else RunOutcome.OK
            ComparisonRow(DeviceInfo("Example", "Test phone"), step, metrics.copy(outcome = outcome,
                wallMs = if (step.trial == BenchmarkTrial.COLD) 9100.0 else 2800.0))
        }
        val block = ComparisonResult(rows, detailed = true).copyText()
        (fakeInputs + fakeOutput).forEach { assertFalse(block.contains(it)) }
        val lines = block.lines()
        assertEquals("# $JANK_HINT", lines.first())
        val headers = lines[1].split('\t')
        listOf("Device", "Backend used", "Fallback reason", "Requested settings", "Used settings",
            "Load ms", "Open + metadata ms", "Context setup ms", "Prefill tok/s", "Decode tok/s",
            "Decode p50 ms", "Decode p95 ms", JANK_HEADER, "Wall ms", "Model already resident", "Result").forEach {
            assertTrue(it, it in headers)
        }
        val cold = lines[2].split('\t')
        val warm = lines[3].split('\t')
        assertEquals(headers.size, cold.size)
        assertEquals(headers.size, warm.size)
        assertEquals("6400.00", cold[headers.indexOf("Load ms")])
        assertEquals("n/a", warm[headers.indexOf("Load ms")])
        assertEquals("畫面卡頓（錯過 3 幀）", warm[headers.indexOf(JANK_HEADER)])
        assertEquals("ok", warm[headers.indexOf("Result")])
        assertFalse(ComparisonResult(rows, detailed = false).copyText().contains("Decode p50 ms"))
        val state = TranslatorState(lastMetrics = rows.first().metrics.copy(wallMs = 99999.0),
            comparison = ComparisonResult(rows, detailed = true))
        assertEquals(block, state.comparison?.copyText())
        assertFalse(block.contains("99999.00"))
    }

    @Test fun failedTrialRecordsErrorAndContinuesButCancellationIsNotSwallowed() {
        val plan = comparisonPlan().take(3)
        val completed = mutableListOf<RunOutcome>()
        var restored = false
        assertThrows(CancellationException::class.java) {
            runComparisonPlan(plan, {}, { step ->
                completed += comparisonAttempt(onFailure = { RunOutcome.ERROR }) {
                    when (step.trial) {
                        BenchmarkTrial.COLD -> throw java.io.IOException()
                        BenchmarkTrial.WARM_FIRST -> RunOutcome.OK
                        BenchmarkTrial.WARM_SECOND -> throw CancellationException()
                    }
                }
            }, { restored = true })
        }
        assertEquals(listOf(RunOutcome.ERROR, RunOutcome.OK), completed)
        assertTrue(restored)
    }
}
