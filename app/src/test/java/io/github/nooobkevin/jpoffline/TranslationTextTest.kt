package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationTextTest {
    @Test
    fun usesOfficialDefaultTemplateAndFullLanguageNames() {
        val request = textRequest("駅はどこですか？", Language.TraditionalChinese)
        assertEquals(
            "Translate the following text into Traditional Chinese. " +
                "Note that you should only output the translated result without any additional explanation:\n\n駅はどこですか？",
            request.prompt(request.text),
        )
        assertTrue(TranslationRequest("駅", Language.SimplifiedChinese).prompt("駅").contains("into Simplified Chinese."))
    }

    @Test
    fun extractsQuotedPhraseAndUsesOfficialStyleTemplateForPoliteRequests() {
        val request = textRequest("How do I say 'where is the station' politely in Japanese?", Language.English)
        assertEquals(TranslationRequest("where is the station", Language.Japanese, polite = true), request)
        assertEquals(
            "Please translate the following text into Japanese. " +
                "Note that the translation style must strictly conform to [polite]:\n\nwhere is the station",
            request.prompt(request.text),
        )
        assertEquals(
            TranslationRequest("thank you", Language.Japanese),
            textRequest("How can I say “thank you” in Japanese?", Language.English),
        )
    }

    @Test
    fun ordersHorizontalOcrBlocksByRowAndColumn() {
        assertEquals(
            "左\n\n右\n\n下",
            joinOcrBlocks(
                listOf(
                    OcrBlock(" 下 ", 4, 70, 90),
                    OcrBlock("右", 80, 10, 30),
                    OcrBlock("左", 20, 12, 32),
                    OcrBlock(" ", 0, 0, 1),
                ),
            ),
        )
    }

    @Test
    fun preservesParagraphsAndSplitsLongTextWithoutBreakingCodePoints() {
        assertEquals(listOf("一段目", "二段目"), translationChunks(" 一段目 \n \n 二段目 "))
        assertEquals(listOf("駅。", "🚉駅", "🚉駅"), translationChunks("駅。🚉駅🚉駅", 9))
        val source = "駅🚉".repeat(900)
        val chunks = translationChunks(source)
        assertTrue(chunks.all { it.encodeToByteArray().size <= 768 })
        assertEquals(source, chunks.joinToString(""))
    }
}
