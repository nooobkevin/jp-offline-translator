package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationTextTest {
    @Test
    fun usesChineseDefaultTemplateForTraditionalChinese() {
        val request = textRequest("すみません、駅はどこですか？", Language.TraditionalChinese)
        assertEquals(
            "将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：\n\nすみません、駅はどこですか？",
            request.prompt(request.text),
        )
    }

    @Test
    fun usesChineseDefaultTemplateForSimplifiedChinese() {
        val request = textRequest("切符売り場はどこですか？", Language.SimplifiedChinese)
        assertEquals(
            "将以下文本翻译为简体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n切符売り場はどこですか？",
            request.prompt(request.text),
        )
    }

    @Test
    fun keepsEnglishDefaultTemplateForEnglishAndJapanese() {
        assertEquals(
            "Translate the following text into English. " +
                "Note that you should only output the translated result without any additional explanation:\n\n駅",
            TranslationRequest("駅", Language.English).prompt("駅"),
        )
        assertEquals(
            "Translate the following text into Japanese. " +
                "Note that you should only output the translated result without any additional explanation:\n\nstation",
            TranslationRequest("station", Language.Japanese).prompt("station"),
        )
    }

    @Test
    fun usesChineseStyleTemplateForPoliteChineseTargets() {
        assertEquals(
            "请将以下文本翻译为繁体中文。\n注意翻译的风格要严格符合【礼貌】\n\n駅",
            TranslationRequest("駅", Language.TraditionalChinese, polite = true).prompt("駅"),
        )
        assertEquals(
            "请将以下文本翻译为简体中文。\n注意翻译的风格要严格符合【礼貌】\n\n駅",
            TranslationRequest("駅", Language.SimplifiedChinese, polite = true).prompt("駅"),
        )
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
            listOf("左", "右", "下"),
            orderOcrBlocks(
                listOf(
                    OcrBlock(" 下 ", 4, 70, 90),
                    OcrBlock("右", 80, 10, 30),
                    OcrBlock("左", 20, 12, 32),
                    OcrBlock(" ", 0, 0, 1),
                ),
            ).map { it.text.trim() },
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
