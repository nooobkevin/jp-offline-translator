package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePipelineTest {
    private val box = ImageRect(.125f, .25f, .625f, .75f)

    @Test fun throttleSkipsWhileBusyAndEnforcesConfiguredAndAdaptiveIntervals() {
        val throttle = LiveThrottle()
        assertTrue(throttle.offer(0, 550, LiveHeat.Normal, false))
        assertFalse(throttle.offer(600, 550, LiveHeat.Normal, false))
        throttle.finish(650)
        assertTrue(throttle.offer(660, 550, LiveHeat.Normal, false))
        throttle.finish(700)
        assertFalse(throttle.offer(1_200, 550, LiveHeat.Normal, false))
        assertFalse(throttle.offer(1_500, 550, LiveHeat.Normal, true))
        assertFalse(throttle.offer(2_000, 550, LiveHeat.Hot, false))
        assertFalse(throttle.offer(2_700, 550, LiveHeat.Critical, false))
        assertTrue(throttle.offer(2_720, 550, LiveHeat.Hot, false))
        throttle.pause(2_750)
        assertEquals(LiveCounts(3, 5, 720, 2_750), throttle.counts(7_000))
        assertFalse(throttle.offer(7_000, 550, LiveHeat.Normal, false, allowed = false))
        assertTrue(throttle.offer(7_001, 550, LiveHeat.Normal, false))
    }

    @Test fun saverExtendsTheIntervalWithoutOverridingCriticalThermalPause() {
        val throttle = LiveThrottle()
        assertTrue(throttle.offer(0, 450, LiveHeat.Normal, false, powerSave = true))
        throttle.finish(50)
        assertFalse(throttle.offer(2_499, 450, LiveHeat.Hot, false, powerSave = true))
        assertFalse(throttle.offer(2_500, 450, LiveHeat.Critical, false, powerSave = true))
        assertTrue(throttle.offer(2_501, 450, LiveHeat.Hot, false, powerSave = true))
        throttle.finish(2_550)
        assertTrue(throttle.offer(2_951, 450, LiveHeat.Normal, false, powerSave = false))
    }

    @Test fun sceneUsesTwoSightingsAndRetainsOverlayForOneMiss() {
        val tracker = LiveTracker()
        val first = LiveParagraph("架空の公園", box)
        val jitter = first.copy(box = box.copy(left = .145f))
        assertTrue(tracker.observe(listOf(first)).isEmpty())
        assertEquals(jitter, tracker.observe(listOf(jitter)).single())
        assertFalse(tracker.still)
        val stable = tracker.observe(listOf(first)).single()
        assertTrue(tracker.still)
        assertTrue(stable.box.left in first.box.left..jitter.box.left)
        assertEquals(stable, tracker.observe(emptyList()).single())
        assertTrue(tracker.observe(emptyList()).isEmpty())
    }

    @Test fun sameTextInDifferentLocationNeedsConfirmationRatherThanTeleporting() {
        val tracker = LiveTracker()
        val original = LiveParagraph("入口", box)
        tracker.observe(listOf(original))
        tracker.observe(listOf(original))
        val moved = original.copy(box = ImageRect(.75f, .25f, .95f, .75f))
        assertEquals(original, tracker.observe(listOf(moved)).single())
        assertEquals(moved, tracker.observe(listOf(moved)).single())
        tracker.reset()
        assertTrue(tracker.observe(listOf(moved)).isEmpty())
    }

    @Test fun textCacheOnlyTranslatesMissesAndIsScopedByTarget() = runBlocking {
        val cache = LiveTranslationCache(capacity = 2)
        val called = mutableListOf<List<String>>()
        val source = LiveParagraph("  合成  案内 ", box)
        val same = source.copy(source = "合成 案内")
        val next = source.copy(source = "展覧会")
        val last = source.copy(source = "入口")
        suspend fun run(target: LiteTarget, inputs: List<LiveParagraph>) = cache.translate(target, inputs) {
            called.add(it)
            it.map { text -> "${target.code}:$text" }
        }
        assertEquals(1, run(LiteTarget.Chinese, listOf(source, same)).second)
        val (text, misses) = run(LiteTarget.Chinese, listOf(next, same))
        assertEquals(listOf("zh:${next.source}", "zh:${source.source}"), text)
        assertEquals(1, misses)
        assertEquals(listOf(listOf(source.source), listOf(next.source)), called)
        assertEquals(1, run(LiteTarget.English, listOf(same)).second)
        assertEquals(1, run(LiteTarget.Chinese, listOf(last)).second)
        assertEquals(1, run(LiteTarget.Chinese, listOf(next)).second)
    }

    @Test fun bufferRotationFillCenterAndMirrorMapToClippedViewPixels() {
        val buffer = ImageSize(640f, 480f)
        val viewport = ImageSize(320f, 320f)
        val normalized = ImageRect(.25f, 0f, .75f, .5f)
        val actual = projectLiveBox(normalized, buffer, 90, viewport) { raw ->
            ImagePoint(normalizedViewX(raw.x, buffer.width), raw.y * (2f / 3f))
        }
        assertEquals(ImageRect(0f, 80f, 160f, 240f), actual)
        val mirrored = projectLiveBox(normalized, buffer, 90, viewport) { raw ->
            ImagePoint(viewport.width - normalizedViewX(raw.x, buffer.width), raw.y * (2f / 3f))
        }
        assertEquals(ImageRect(160f, 80f, 320f, 240f), mirrored)
    }

    private fun normalizedViewX(x: Float, width: Float) = (x - (width - 480f) / 2f) * (2f / 3f)

    @Test fun metricsExportNumericDataOnly() {
        val stats = LiveReport(LiveCounts(2, 40, 100, 500), 31, 2, 10, 52, 1, 0)
        val lines = stats.tsv().lines()
        assertEquals(lines[0].split('\t').size, lines[1].split('\t').size)
        assertEquals("2\t40\t100\t500\t200\t31\t2\t10\t52\t1\t0", lines[1])
        assertTrue(lines[1].split('\t').all { it.toLongOrNull() != null })
    }
}
