package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParagraphsTest {
    private fun row(text: String, left: Int, top: Int, width: Int, height: Int = 20, block: Int = 0): OcrLine {
        val rect = ImageRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat())
        return OcrLine(text, left, top, top + height, rect.quad(), block)
    }

    private fun assertWrapped(first: String, second: String, tailWidth: Int = 120, columnWidth: Int? = null) {
        val source = listOf(row(first, 10, 34, 120), row(second, 10, 58, tailWidth))
        val witness = columnWidth?.let { row("展示の案内です。", 10, 10, it) }
        val groups = groupParagraphs(listOfNotNull(witness) + source)
        val paragraph = if (witness == null) groups.single() else {
            assertEquals(listOf(listOf(0), listOf(1, 2)), groups.map(OcrParagraph::rows))
            groups.last()
        }
        assertEquals(normalizeJapaneseOcr(first + second), paragraph.line.text)
    }

    @Test fun wrapsCapacityCounter() = assertWrapped("定員は20", "名です")

    @Test fun wrapsVenueOrdinal() = assertWrapped("第3", "会場")

    @Test fun wrapsTimeBeforeMinutesSeparator() = assertWrapped("営業時間は10", ":30")

    @Test fun compoundWrapsAreNotTiedToSpecificNamesOrLabels() {
        assertWrapped("国立科学", "博物館", tailWidth = 90, columnWidth = 130)
        assertWrapped("京都国立", "植物園", tailWidth = 90, columnWidth = 130)
    }

    @Test fun standaloneAndCenteredTitlesStaySplit() {
        val titles = listOf("東京国立" to "博物館", "お問い合わせ" to "受付", "京都市立" to "美術館",
            "チケット" to "受付", "オンライン" to "予約")
        for ((title, label) in titles) {
            val standalone = listOf(row(title, 10, 34, 120), row(label, 10, 58, 90))
            assertSeparateRows(standalone)
            assertSeparateRows(listOf(row("展示の案内です。", 10, 10, 130, block = 1)) + standalone)
            val centeredTitle = listOf(row(title, 20, 34, 120), row(label, 20, 58, 90))
            assertSeparateRows(listOf(row("展示の案内です。", 10, 10, 140)) + centeredTitle)
        }
    }

    @Test fun compoundWrapCannotUseThePairOrAnotherColumnAsItsEdge() {
        val pair = listOf(row("東京国立", 10, 34, 120), row("博物館", 10, 58, 90))
        assertSeparateRows(pair)
        assertSeparateRows(listOf(row("展示の案内です。", 10, 10, 190)) + pair)
        assertSeparateRows(listOf(row("展示の案内です。", 210, 10, 120)) + pair)
        assertSeparateRows(listOf(row("展示の案内です。", 10, 10, 120, block = 1)) + pair)
    }

    @Test fun narrowDirectoryColumnsRemainFourSeparateRows() {
        val rows = listOf(row("公共施設", 8, 8, 80), row("宿泊施設", 200, 8, 80, block = 1),
            row("図書館", 8, 32, 60), row("美術館", 200, 32, 60, block = 1))
        assertSeparateRows(rows)
        assertSeparateRows(rows.map { it.copy(block = 0) })
    }

    @Test fun compoundHeuristicDoesNotJoinAHeadingToAnAdjacentLabel() {
        fun check(first: String, next: String, firstWidth: Int = 120, tailWidth: Int = 60,
            tailTop: Int = 58, tailBlock: Int = 0) {
            assertSeparateRows(listOf(row("展示の案内です。", 10, 10, firstWidth + 10),
                row(first, 10, 34, firstWidth), row(next, 10, tailTop, tailWidth, block = tailBlock)))
        }
        for (next in listOf("受付時間", "受付: 9:00", "受付：９時", "・受付")) {
            check("お問い合わせ", next)
        }
        check("お問い合わせ", "受付", firstWidth = 70, tailWidth = 120)
        check("チケット", "受付", tailBlock = 1)
        check("東京国立", "博物館", tailWidth = 110)
        check("お問い合わせ", "受付", tailTop = 68)
        for ((first, next) in listOf("観覧料金" to "案内所", "エレベーター" to "出口",
            "チケット" to "窓口", "お支払い" to "受付", "開館時間" to "博物館")) {
            check(first, next, first.length * 20, next.length * 20)
        }
    }

    @Test fun ordinalContinuationMustEndAtAWordBoundary() {
        assertWrapped("第１０", "会場です")
        assertWrapped("第３", "章まで")
        assertWrapped("第3", "回、")
        for ((first, next) in listOf("第2" to "部屋", "第3" to "回戦表", "第3" to "会場名", "第3" to "章 目次")) {
            assertSeparateRows(listOf(row(first, 10, 10, 120), row(next, 10, 34, 120)))
        }
    }

    @Test fun numberContinuationsRequireProseRatherThanTrailingItemOrLabelValues() {
        assertWrapped("参加者が２０", "人です")
        assertWrapped("開始は２３", "：５９までです")
        val labels = listOf(
            "会議室 2" to "号", "セット 20" to "名", "セット 500" to "名まで",
            "品番 12" to ":30", "おにぎり 150" to "台", "会議室2" to "号",
            "合計 20" to "名です", "定員 20" to "人", "茶 500" to "mL",
            "営業時間は24" to ":30", "営業時間は10" to ":99", "定員は20" to "名前",
        )
        for ((first, next) in labels) {
            assertSeparateRows(listOf(row(first, 10, 10, 120), row(next, 10, 34, 120)))
        }
    }

    @Test fun counterContinuationDoesNotJoinAcrossAReceiptAmount() {
        val source = listOf(row("合計 ¥20", 10, 10, 120), row("名です", 10, 34, 120))
        assertEquals(source.map(OcrLine::text), groupParagraphs(source).map { it.line.text })
    }

    @Test fun horizontalWrapUsesOneUnitAndMapsTranslationToOriginalRowsInReadingOrder() {
        val source = listOf(
            row("営業しています。", 10, 48, 132),
            row("本日は午後まで", 10, 22, 160),
            row("案内", 12, 8, 36, 10, 2),
        )
        val paragraphs = groupParagraphs(source)
        assertEquals(listOf("案内", "本日は午後まで営業しています。"), paragraphs.map { it.line.text })
        assertEquals(listOf(1, 0), paragraphs[1].rows)
        val translated = listOf("指南", "今天营业至下午。")
        val mapped = mapParagraphRows(source, paragraphs, translated)
        assertEquals(listOf(2, 1, 0), mapped.map(TranslatedRow::index))
        assertEquals(listOf("指南", "今天营业", "至下午。"), mapped.map(TranslatedRow::text))
        assertTrue(mapped.all { it.text.isNotEmpty() })
        assertEquals(listOf(8f, 22f, 48f), mapped.map { source[it.index].region?.bounds?.top })
    }

    @Test fun proportionalSplitKeepsNumbersAndWordsWholeAndCanLeaveABoxEmpty() {
        val source = listOf(row("本日は", 10, 10, 120), row("営業を続けます。", 10, 34, 120))
        val paragraphs = groupParagraphs(source)
        assertEquals(listOf(TranslatedRow(0, "Total"), TranslatedRow(1, "¥1,280 today")),
            mapParagraphRows(source, paragraphs, listOf("Total ¥1,280 today")))
        assertEquals(listOf(TranslatedRow(0, "Open"), TranslatedRow(1, "10:00-18:00")),
            mapParagraphRows(source, paragraphs, listOf("Open 10:00-18:00")))
        assertEquals(listOf(TranslatedRow(0, ""), TranslatedRow(1, "Closed")),
            mapParagraphRows(source, paragraphs, listOf("Closed")))
        assertEquals(emptyList<TranslatedRow>(), mapParagraphRows(source, paragraphs, listOf("  ")))
    }

    @Test fun quadSamplingStaysOutsideTheSkewedSourceBoxAndRejectsOutliers() {
        val quad = ImageQuad(ImagePoint(40f, 10f), ImagePoint(95f, 65f),
            ImagePoint(80f, 80f), ImagePoint(25f, 25f))
        val paper = 0xffc9e6d5.toInt()
        val tint = sampleQuadBackground(quad, 110, 110) { column, row ->
            if (column - row in 30..31 || column < 35) 0xff131415.toInt() else paper
        }
        assertEquals(paper, tint)
        assertEquals(0xff000000.toInt(), contrastInk(tint))
    }

    @Test fun verticalColumnsReadRightToLeftAndFragmentsReadTopDown() {
        val source = listOf(
            row("お入りください。", 74, 12, 20, 118),
            row("を閉めて", 100, 84, 20, 60),
            row("戸口", 100, 20, 20, 60),
            row("別の欄", 10, 6, 18, 88, 3),
        )
        val paragraphs = groupParagraphs(source)
        assertEquals(listOf("戸口を閉めてお入りください。", "別の欄"), paragraphs.map { it.line.text })
        assertEquals(listOf(2, 1, 0), paragraphs[0].rows)
        assertTrue(paragraphs.all(OcrParagraph::vertical))
        val mapped = mapParagraphRows(source, paragraphs, listOf("关门后请进。", "另一栏"))
        assertEquals(listOf(2, 1, 0, 3), mapped.map(TranslatedRow::index))
        assertEquals("关门后请进。", mapped.take(3).joinToString("") { it.text })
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
            Triple("価格は￥1,", "280円です", "価格は¥1,280円です"),
            Triple("営業時間09:", "30～18:00", "営業時間09:30~18:00"),
            Triple("電話03-1234-", "5678へ", "電話03-1234-5678へ"),
            Triple("内容量は500", "mLです", "内容量は500mLです"),
        )
        for ((first, next, expected) in cases) {
            assertEquals(expected, groupParagraphs(listOf(row(first, 8, 8, 100), row(next, 8, 32, 90))).single().line.text)
        }
        assertEquals(listOf("120円", "300円", "内線:9"), groupParagraphs(listOf(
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
            Triple("合計 ¥1,", "280（税込）", "合計 ¥1,280(税込)"),
            Triple("重さは3.", "5kgです", "重さは3.5kgです"),
            Triple("開始は10:", "30からです", "開始は10:30からです"),
            Triple("本日全品50", "%オフです", "本日全品50%オフです"),
            Triple("価格は１，", "２８０円です", "価格は1,280円です"),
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

    @Test fun latinAndNumericRowsKeepTheirOriginalBoxes() {
        for ((first, second) in listOf(
            "Open" to "Gallery", "Open daily" to "10:00-18:00", "Total ¥1,280" to "tax included",
        )) {
            assertSeparateRows(listOf(row(first, 10, 10, 140), row(second, 10, 35, 110)))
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
        val mapped = mapParagraphRows(rows, result, listOf("今天休业。", "另一个框", "指南"))
        assertEquals(listOf(0, 2, 4, 3), mapped.map(TranslatedRow::index))
        assertEquals("指南", mapped.last().text)
    }

    private fun assertSeparateRows(rows: List<OcrLine>, order: List<Int> = rows.indices.toList()) {
        val result = groupParagraphs(rows)
        assertEquals(order.map { listOf(it) }, result.map(OcrParagraph::rows))
        assertEquals(order.map { normalizeJapaneseOcr(rows[it].text) }, result.map { it.line.text })
        assertEquals(order.map { rows[it].region }, result.map { it.line.region })
        val translations = order.map { "译文$it" }
        assertEquals(order.zip(translations).map { (index, text) -> TranslatedRow(index, text) },
            mapParagraphRows(rows, result, translations))
    }
}
