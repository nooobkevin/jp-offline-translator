package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageTranslationTest {
    @Test
    fun createsSeparatePromptsInReadingOrderAndKeepsGeometryIndices() {
        val lower = OcrBlock("駅はこちら", 5, 65, 85)
        val right = OcrBlock("乗船口", 100, 8, 24)
        val left = OcrBlock("乗船券", 8, 10, 25)
        val empty = OcrBlock("  ", 0, 0, 0)
        val ordered = orderOcrBlocks(listOf(lower, right, left, empty))
        val jobs = planImageTranslation(ordered, Language.TraditionalChinese).toList()
        assertEquals(listOf(left, right, lower), ordered)
        assertEquals(listOf(0, 1, 2), jobs.map { it.index })
        assertEquals(
            ordered.map { "将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n${it.text}" },
            jobs.map { it.prompts.single() },
        )
    }

    @Test
    fun keepsNumericAndPunctuationBlocksButDoesNotGuessLatinLanguage() {
        val texts = listOf("１２：３０", "2026-12-03", "… ／", "Gate A", "乗船 12", " ")
        val jobs = planImageTranslation(texts.map { OcrBlock(it, 0, 0, 1) }, Language.English).toList()
        assertEquals(texts.dropLast(1), jobs.map { it.original })
        assertEquals(listOf(0, 0, 0, 1, 1), jobs.map { it.prompts.size })
        assertTrue(jobs[3].prompts.single().endsWith("\n\nGate A"))
    }

    @Test
    fun chunksLongBlockWithoutLosingItsAssociation() {
        val text = "港".repeat(300)
        val request = TranslationRequest(text, Language.English)
        val jobs = planImageTranslation(listOf(OcrBlock(text, 0, 0, 1)), Language.English).toList()
        val job = jobs.single()
        assertEquals(0, job.index)
        assertEquals(text, job.original)
        assertEquals(listOf(request.prompt("港".repeat(256)), request.prompt("港".repeat(44))), job.prompts)
    }
}
