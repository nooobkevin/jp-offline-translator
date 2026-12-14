package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PackedWeightsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun clearRemovesPackedFilesAndInterruptedWritesButKeepsTheLockAndOtherFiles() {
        val directory = folder.newFolder()
        val payload = directory.resolve("weights-0").apply { writeText("synthetic") }
        val partial = directory.resolve("weights-15.tmp").apply { writeText("partial") }
        val lock = directory.resolve("lock").apply { createNewFile() }
        val other = directory.resolve("unrelated").apply { createNewFile() }
        assertTrue(clearPackedWeights(directory))
        assertFalse(payload.exists())
        assertFalse(partial.exists())
        assertTrue(lock.exists())
        assertTrue(other.exists())
        assertTrue(clearPackedWeights(directory))
        assertTrue(clearPackedWeights(directory.resolve("not-created")))
    }

    @Test fun cacheStatusesAndOnlyStructuredNativeMetricsReachTheReport() {
        val prefix = "Model load: 6400.0 ms\nOpen + metadata: 100.0 ms\nMapping + buffer setup: 2.0 ms\n" +
            "Weight load + repack: 2.0 ms\nLoad mode: mmap; mapped 194.22 MiB; repacked 1394.11 MiB\n" +
            "Warmup: 0 ms (disabled)\nCPU extra buffers: on\n"
        for (status in RepackCacheStatus.entries) {
            val load = LoadMetrics.read(prefix + "Repack cache: ${status.label}; bytes 1200000000; read 84.50 ms; write 0.00 ms", true)
            assertEquals(status, load.cacheStatus)
            assertEquals(1200000000L, load.cacheBytes)
            assertEquals(84.5, checkNotNull(load.cacheReadMs), 0.0)
        }
        assertEquals(LoadMetrics(), LoadMetrics.read(prefix + "Repack cache: /synthetic/path; bytes 2; read 0.00 ms; write 0.00 ms", true))
    }
}
