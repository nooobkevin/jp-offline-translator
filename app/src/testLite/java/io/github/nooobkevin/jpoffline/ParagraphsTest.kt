package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParagraphsTest {
    private fun row(text: String, left: Int, top: Int, width: Int, height: Int = 20, block: Int = 0): OcrLine {
        val rect = ImageRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat())
        return OcrLine(text, left, top, top + height, rect.quad(), block)
    }

    @Test fun horizontalWrapUsesOneUnitAndUnionOverlayInReadingOrder() {
        val paragraphs = groupParagraphs(listOf(
            row("営業しています。", 10, 48, 132),
            row("本日は午後まで", 10, 22, 160),
            row("案内", 12, 8, 36, 10, 2),
        ))
        assertEquals(listOf("案内", "本日は午後まで営業しています。"), paragraphs.map { it.line.text })
        assertEquals(listOf(1, 0), paragraphs[1].rows)
        val mapped = layoutLineBoxes(paragraphs.map { it.line.region }, ImageSize(150f, 100f))
        assertEquals(OverlayLineBox(1, ImageRect(10f, 22f, 150f, 68f)), mapped[1])
    }

    @Test fun verticalColumnsReadRightToLeftAndFragmentsReadTopDown() {
        val paragraphs = groupParagraphs(listOf(
            row("お入りください。", 74, 12, 20, 118),
            row("を閉めて", 100, 84, 20, 60),
            row("戸口", 100, 20, 20, 60),
            row("別の欄", 10, 6, 18, 88, 3),
        ))
        assertEquals(listOf("戸口を閉めてお入りください。", "別の欄"), paragraphs.map { it.line.text })
        assertEquals(listOf(2, 1, 0), paragraphs[0].rows)
        assertTrue(paragraphs.all(OcrParagraph::vertical))
    }

    @Test fun twoHorizontalLanesDoNotJoinEvenWhenOcrUsesOneBlock() {
        val paragraphs = groupParagraphs(listOf(
            row("受付はこちら", 200, 39, 130),
            row("晴れの予報", 10, 39, 116),
            row("案内所の", 200, 12, 140),
            row("明日は", 10, 15, 126),
            row("縦書きです", 355, 80, 18, 85),
        ))
        assertEquals(listOf("明日は晴れの予報", "案内所の受付はこちら", "縦書きです"),
            paragraphs.map { it.line.text })
        assertEquals(listOf(listOf(3, 1), listOf(2, 0), listOf(4)), paragraphs.map { it.rows })
    }

    @Test fun gapsFontSizeAlignmentAndBlockChangesKeepUnitsSeparate() {
        val paragraphs = groupParagraphs(listOf(
            row("見出し", 10, 4, 110, 30), row("本文", 10, 35, 92, 12),
            row("別段落", 10, 80, 92, 12), row("字下げ", 30, 94, 92, 12),
            row("別ブロック", 30, 107, 92, 12, 1),
        ))
        assertEquals(5, paragraphs.size)
    }

    @Test fun pricesQuantitiesTimesAndPhoneNumbersKeepTheirCharacters() {
        val cases = listOf(
            Triple("価格は￥1,", "280円です", "価格は￥1,280円です"),
            Triple("営業時間09:", "30～18:00", "営業時間09:30～18:00"),
            Triple("電話03-1234-", "5678へ", "電話03-1234-5678へ"),
            Triple("内容量は500", "mLです", "内容量は500mLです"),
            Triple("Open", "Gallery", "Open Gallery"),
        )
        for ((first, next, expected) in cases) {
            assertEquals(expected, groupParagraphs(listOf(row(first, 8, 8, 100), row(next, 8, 32, 90))).single().line.text)
        }
        assertEquals(listOf("120円", "300円", "内線：9"), groupParagraphs(listOf(
            row("120円", 8, 8, 100), row("300円", 8, 32, 100), row("内線：g", 8, 56, 90, block = 1),
        )).map { it.line.text })
    }
}
