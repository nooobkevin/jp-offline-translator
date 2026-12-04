package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.system.measureNanoTime

class LiteHostTimingTest {
    @Test fun syntheticGeometryAndScheduling() = runBlocking {
        val blocks = List(48) { index ->
            val left = (index % 6) * 250f
            val top = index / 6 * 116f
            ImageRect(left, top, left + 180f, top + 60f).quad()
        }
        val size = ImageSize(1600f, 1040f)
        val viewport = ImageSize(393f, 850f)
        fun layout(): List<ImagePoint> {
            val fit = fitImage(size, viewport)
            return layoutLineBoxes(blocks, size).map { fit.map(it.bounds.center) }
        }
        repeat(300) { assertEquals(48, layout().size) }
        val geometry = List(101) { measureNanoTime { layout() } }.sorted()[50] / 1_000
        suspend fun schedule(workers: Int) = List(9) {
            measureNanoTime {
                val offsets = translateBlocks(blocks.indices.toList(), workers) { index ->
                    delay(2)
                    index * 2
                }
                assertEquals(blocks.indices.map { it * 2 }, offsets)
            }
        }.sorted()[4] / 1_000
        println("geometry_48_blocks_p50_us=$geometry")
        println("simulated_2ms_tasks_serial_48_blocks_p50_us=${schedule(1)}")
        println("simulated_2ms_tasks_4_workers_48_blocks_p50_us=${schedule(4)}")
    }
}
