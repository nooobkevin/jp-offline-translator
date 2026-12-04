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

    @Test fun alignedReceiptRowsWithTrailingPricesOrQuantitiesStaySeparate() {
        assertSeparateRows(listOf(
            row("おにぎり 鮭 ¥150", 10, 10, 164),
            row("緑茶 500ml ¥120", 10, 34, 157),
            row("たまごサンド ¥320", 10, 58, 173),
            row("調理用の水 500mL", 10, 82, 162),
            row("本日のおすすめの持ち帰りセット", 10, 106, 250),
        ))
        assertSeparateRows(listOf(row("Lunch ¥150", 10, 10, 164), row("coffee with milk", 10, 34, 157)))
    }

    @Test fun sameBlockShortMenuItemsLabelsAndBulletsStaySeparate() {
        val menus = listOf(
            "コーヒー" to "紅茶",
            "営業時間" to "定休日",
            "営業時間:" to "定休日",
            "・コーヒー" to "・紅茶",
            "1. 本日の特製コーヒー" to "2. 季節のおすすめ紅茶",
        )
        for ((first, second) in menus) {
            assertSeparateRows(listOf(row(first, 10, 10, 100), row(second, 10, 35, 85)))
        }
    }

    @Test fun twoColumnListKeepsRowOrderAndEachOriginalQuad() {
        val secondPrice = row("¥420", 200, 46, 50)
        val firstItem = row("季節のブレンドコーヒー", 10, 10, 168)
        val secondItem = row("香り豊かなアールグレイ", 10, 44, 170)
        val firstPrice = row("¥450", 200, 12, 50).copy(region = ImageQuad(
            ImagePoint(202f, 12f), ImagePoint(251f, 14f), ImagePoint(249f, 32f), ImagePoint(200f, 30f),
        ))
        assertSeparateRows(listOf(secondPrice, secondItem, firstPrice, firstItem), listOf(3, 2, 1, 0))
    }

    @Test fun splitValuesJoinButCompleteStackedValuesDoNot() {
        val cases = listOf(
            Triple("合計 ¥1,", "280（税込）", "合計 ¥1,280（税込）"),
            Triple("重さは3.", "5kgです", "重さは3.5kgです"),
            Triple("開始は10:", "30からです", "開始は10:30からです"),
            Triple("本日全品50", "%オフです", "本日全品50%オフです"),
            Triple("価格は１，", "２８０円です", "価格は１，２８０円です"),
        )
        for ((first, second, expected) in cases) {
            val result = groupParagraphs(listOf(row(first, 10, 10, 140), row(second, 10, 35, 110))).single()
            assertEquals(expected, result.line.text)
            assertEquals(listOf(0, 1), result.rows)
        }
        assertSeparateRows(listOf(
            row("¥1,280", 10, 10, 100), row("¥980", 10, 35, 85),
            row("10:30", 10, 60, 85), row("11:45", 10, 85, 85),
        ))
    }

    @Test fun latinNumericWordBoundariesGetSpaces() {
        val cases = listOf(
            Triple("Open daily", "10:00-18:00", "Open daily 10:00-18:00"),
            Triple("Total ¥1,280", "tax included", "Total ¥1,280 tax included"),
        )
        for ((first, second, expected) in cases) {
            assertEquals(expected,
                groupParagraphs(listOf(row(first, 10, 10, 140), row(second, 10, 35, 110))).single().line.text)
        }
    }

    @Test fun blankAndUnboxedRowsDoNotShiftOriginalIndices() {
        val rows = listOf(
            row("本日は", 8, 8, 120), row("   ", 8, 20, 50), row("休業します。", 8, 32, 110),
            OcrLine("案内", 0, 0, 0, null, 0), row("別の枠", 300, 300, 60, block = 5),
        )
        val result = groupParagraphs(rows)
        assertEquals(listOf(listOf(0, 2), listOf(4), listOf(3)), result.map(OcrParagraph::rows))
        assertEquals(ImageRect(8f, 8f, 128f, 52f), result.first().line.region?.bounds)
        assertEquals(rows[4].region, result[1].line.region)
        assertEquals(null, result.last().line.region)
    }

    private fun assertSeparateRows(rows: List<OcrLine>, order: List<Int> = rows.indices.toList()) {
        val result = groupParagraphs(rows)
        assertEquals(order.map { listOf(it) }, result.map(OcrParagraph::rows))
        assertEquals(order.map { rows[it].text }, result.map { it.line.text })
        assertEquals(order.map { rows[it].region }, result.map { it.line.region })
    }
}
