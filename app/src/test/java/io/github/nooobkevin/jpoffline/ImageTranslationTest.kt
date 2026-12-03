package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ImageTranslationTest {
    @Test
    fun createsSeparatePromptsInReadingOrderAndKeepsGeometryIndices() {
        val lower = OcrLine("駅はこちら", 5, 65, 85)
        val right = OcrLine("乗船口", 100, 8, 24)
        val left = OcrLine("乗船券", 8, 10, 25)
        val empty = OcrLine("  ", 0, 0, 0)
        val ordered = orderOcrLines(listOf(lower, right, left, empty))
        val jobs = planImageTranslation(ordered, Language.TraditionalChinese).toList()
        assertEquals(listOf(left, right, lower), ordered)
        assertEquals(listOf(0, 1, 2), jobs.map { it.index })
        assertEquals(
            ordered.map { "将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n${it.text}" },
            jobs.map { it.prompts.single() },
        )
    }

    @Test
    fun keepsNumericAndPunctuationLinesButDoesNotGuessLatinLanguage() {
        val texts = listOf("１２：３０", "2026-12-03", "… ／", "Gate A", "乗船 12", " ")
        val jobs = planImageTranslation(texts.map { OcrLine(it, 0, 0, 1) }, Language.English).toList()
        assertEquals(texts.dropLast(1), jobs.map { it.original })
        assertEquals(listOf(0, 0, 0, 1, 1), jobs.map { it.prompts.size })
        assertTrue(jobs[3].prompts.single().endsWith("\n\nGate A"))
    }

    @Test
    fun chunksLongLineWithoutLosingItsAssociation() {
        val text = "港".repeat(300)
        val request = TranslationRequest(text, Language.English)
        val jobs = planImageTranslation(listOf(OcrLine(text, 0, 0, 1)), Language.English).toList()
        val job = jobs.single()
        assertEquals(0, job.index)
        assertEquals(text, job.original)
        assertEquals(listOf(request.prompt("港".repeat(256)), request.prompt("港".repeat(44))), job.prompts)
    }

    @Test
    fun targetAndAdjacentContextStaySeparateAndMapToStableLineIndices() {
        val lines = listOf("お店", "東京", "クーポン", "コットン ￥299", "牛乳 ￥288")
            .mapIndexed { index, text -> OcrLine(text, 0, index * 10, index * 10 + 8) }
        val jobs = planImageTranslation(lines, Language.English, withContext = true).toList()
        assertEquals(lines.indices.toList(), jobs.map { it.index })
        val product = jobs[3].prompts.single()
        assertTrue(product.contains("クーポン\n牛乳 ￥288"))
        assertFalse(product.contains("東京"))
        assertEquals(1, product.split("コットン ￥299").size - 1)
        assertTrue(product.endsWith(jobs[3].isolatedPrompts.single()))
    }

    @Test
    fun contextualChineseKeepsExactChineseTemplateAfterChineseInstructions() {
        val lines = listOf(OcrLine("領収書", 0, 0, 8), OcrLine("合計", 0, 10, 18))
        for (target in listOf(Language.TraditionalChinese, Language.SimplifiedChinese)) {
            val prompt = planImageTranslation(lines, target, withContext = true).last().prompts.single()
            assertTrue(prompt.startsWith("相邻行（仅供参考，不要翻译）：\n領収書"))
            assertTrue(prompt.endsWith("将以下文本翻译为${target.chineseName}，注意只需要输出翻译后的结果，不要额外解释：\n\n合計"))
        }
    }

    @Test
    fun retriesContextThatLeaksOtherLinesOrChangesAmounts() {
        val lines = listOf(OcrLine("合計 ￥1,300", 0, 0, 8), OcrLine("お釣り ￥700", 0, 10, 18))
        val job = planImageTranslation(lines, Language.English, withContext = true).first()
        assertTrue(job.needsRetry(0, "Change ¥700"))
        assertTrue(job.needsRetry(0, "Total ¥1300\nChange ¥700"))
        assertTrue(job.needsRetry(0, "Total ¥1300\nThank you"))
        assertTrue(job.needsRetry(0, ""))
        assertTrue(job.needsRetry(0, "Total ¥1300", hitLimit = true))
        assertFalse(job.needsRetry(0, "Total ￥１，３００"))
    }
}
