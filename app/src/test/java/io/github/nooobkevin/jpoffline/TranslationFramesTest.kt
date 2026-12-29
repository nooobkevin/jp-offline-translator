package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationFramesTest {
    @Test fun countsMissedDeadlinesAndDroppedReportsWithinEachRun() {
        val frames = TranslationFrames()
        frames.begin(100)
        frames.record(99, 20, 10, 0)
        frames.record(100, 8, 10, 0)
        frames.record(101, 10, 10, 2)
        assertEquals(TranslationFrameResult(2, 1, 2), frames.finish())
        frames.record(102, 20, 10, 3)
        frames.begin(110)
        assertEquals(TranslationFrameResult(0, 0, 0), frames.finish())
    }

    @Test fun displayUpdatesRunAtMostTenTimesPerSecond() {
        val throttle = UpdateThrottle()
        assertTrue(throttle.ready(0))
        assertFalse(throttle.ready(99))
        assertTrue(throttle.ready(100))
        assertFalse(throttle.ready(101))
        assertTrue(throttle.ready(200))
    }
}
