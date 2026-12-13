package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyMtRefinerTest {
    @Test fun batchPromptHoistsFixedInstructionsIntoReusablePrefix() {
        val first = buildRefineBatchPrompt(listOf("本日は休業です", "営業時間 10:00-18:00"), LiteTarget.Chinese)
        val second = buildRefineBatchPrompt(listOf("入口は右側です"), LiteTarget.Chinese)
        assertEquals(first.prefix, second.prefix)
        assertTrue(first.prefix.contains("保留所有行号"))
        assertTrue(first.body.contains("1. 本日は休業です"))
        assertTrue(first.body.contains("2. 営業時間 10:00-18:00"))
    }

    @Test fun streamingRowParserEmitsEachValidatedRowWhenNextRowIsComplete() {
        val emitted = mutableListOf<Pair<Int, String>>()
        val parser = StreamingRowParser(listOf("星見図書館", "入館料：￥1,280", "入口は右側です。")) { idx, text ->
            emitted.add(idx to text)
        }
        parser.append("1. 星见图书馆\n2. 入场费".encodeToByteArray())
        assertTrue(emitted.isEmpty())
        parser.append("：￥1,280\n".encodeToByteArray())
        assertEquals(listOf(0 to "星见图书馆"), emitted)
        parser.append("3. 入口在右侧。\n".encodeToByteArray())
        assertEquals(listOf(0 to "星见图书馆", 1 to "入场费：￥1,280"), emitted)
        parser.finish()
        assertEquals(listOf(0 to "星见图书馆", 1 to "入场费：￥1,280", 2 to "入口在右侧。"), emitted)
    }

    @Test fun streamingRowParserRejectsRowWithCorruptedDigits() {
        val emitted = mutableListOf<Pair<Int, String>>()
        val parser = StreamingRowParser(listOf("入館料：￥1,280")) { idx, text ->
            emitted.add(idx to text)
        }
        parser.append("1. 入场费：￥9,999\n".encodeToByteArray())
        parser.finish()
        assertTrue(emitted.isEmpty())
        assertFalse(digitsCompatible("入館料：￥1,280", "入场费：￥9,999"))
        assertTrue(digitsCompatible("入館料：￥1,280", "入场费：￥1,280"))
    }

    @Test fun chunkRefineItemsRespectsCharAndItemLimits() {
        val items = (0 until 10).map { HyMtBatchItem(it, "テスト文$it") }
        val chunks = chunkRefineItems(items, maxChars = 420, maxItems = 4)
        assertEquals(listOf(4, 4, 2), chunks.map { it.size })
    }
}
