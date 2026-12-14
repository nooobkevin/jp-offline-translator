package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteQualityTest {
    @Test fun syntheticCasesMatchGroupingMtRequestsAndRestoration() {
        for (case in syntheticQualityCases) {
            val groups = groupParagraphs(case.lines)
            val plan = planLiteSources(groups.map(OcrParagraph::source), chinese = true)
            assertEquals(case.name, case.groups, groups.map(OcrParagraph::rows))
            assertEquals(case.name, case.requests, plan.requests)
            assertEquals(case.name, case.restored, plan.restore(plan.requests))
        }
    }

    @Test fun latinSpellingWhitespaceAndPunctuationAreNotNormalized() {
        val english = "  Ｃafé Étoile / A-2 0 9  "
        assertEquals(RowScript.Latin, english.rowScript())
        assertEquals(RowScript.Mixed, "出口 Exit".rowScript())
        assertEquals(RowScript.Japanese, "ﾁｪｯｸｲﾝ".rowScript())
        assertEquals(RowScript.Other, "09:30".rowScript())
        val plan = planLiteText(listOf(english, "入口  Café Étoile →", "案内は A20O9 まで"), chinese = false)
        assertEquals(listOf("入口", "案内は", "まで"), plan.requests)
        assertEquals(listOf(english, "Entrance  Café Étoile →", "Information A20O9 until"),
            plan.restore(listOf("Entrance", "Information", "until")))
    }

    @Test fun conservativeRepairsDoNotAlterRoomCodesOrAmbiguousKanji() {
        assertEquals("209号室", normalizeJapaneseOcr("2O9号室"))
        assertEquals("ＦＯＯ 2O9", normalizeJapaneseOcr("ＦＯＯ 2O9"))
        assertEquals("カード・エレベーター、第一会場", normalizeJapaneseOcr("カ一ド･エレベ一ター、第一会場"))
        assertEquals("コー ヒーは100~200円", normalizeJapaneseOcr("ｺｰ ﾋｰは１００〜２００円"))
        assertEquals("第1 2区画", normalizeJapaneseOcr("第1 2区画"))
    }

    @Test fun hospitalityGlossaryUsesKnownLabelsOnly() {
        val terms = linkedMapOf("号室" to "房间", "お名前:" to "姓名:", "清掃" to "清洁",
            "営業時間" to "营业时间", "フロント" to "前台", "チェックイン" to "入住登记",
            "チェックアウト" to "退房", "禁煙" to "禁止吸烟", "定休日" to "固定休息日",
            "受付" to "接待处", "受付時間" to "接待时间", "受付時間：9:00" to "接待时间:9:00",
            "注意" to "注意", "営業時間: 9:30~17:00" to "营业时间: 9:30~17:00")
        val plan = planLiteText(terms.keys.toList(), chinese = true)
        assertTrue(plan.requests.isEmpty())
        assertEquals(terms.values.toList(), plan.restore(emptyList()))
        assertTrue(plan.units.all { it.single().glossary })
        assertEquals(listOf("受付係がご案内します。"), planLiteText(listOf("受付係がご案内します。"), true).requests)
        assertEquals(terms.keys.map(::normalizeJapaneseOcr), planLiteText(terms.keys.toList(), chinese = false).requests)
        val honorific = planLiteText(listOf("Smith 様"), chinese = true)
        assertEquals(listOf("様"), honorific.requests)
        assertFalse(honorific.units.flatten().any(LiteSpan::glossary))
    }

    @Test fun reflowDoesNotPaintOverIndependentLatinOrPriceRows() {
        val input = syntheticQualityCases.first()
        val groups = groupParagraphs(input.lines)
        val plan = planLiteSources(groups.map(OcrParagraph::source), chinese = true)
        assertFalse(plan.hasTranslation(1))
        val restored = plan.restore(listOf("植物温室开放至本周末。"))
        assertEquals(listOf(0, 2), mapLiteRows(input.lines, groups, plan, restored).map(TranslatedRow::index))
        assertEquals("Weekend tour", restored[1])
    }

    @Test fun staggeredColumnsPreserveContextAcrossAnUnrelatedBandButNotAcrossAnInColumnLabel() {
        val first = qualityRow("植物温室は今週末まで", 12, 10, 178, block = 1)
        val leftContinuation = qualityRow("公開しています。", 13, 36, 157, block = 2)
        val side = qualityRow("Weekend tour", 240, 26, 118, height = 10)
        assertEquals(listOf(listOf(0, 2), listOf(1)), groupParagraphs(listOf(first, side, leftContinuation)).map { it.rows })
        val middle = qualityRow("Visitors only", 15, 26, 110, height = 10)
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)),
            groupParagraphs(listOf(first, middle, leftContinuation)).map { it.rows })
    }

    @Test fun onlyTightOcrElementGapsRepairSplitKanaAndDigits() {
        fun element(text: String, left: Float, right: Float) = OcrElement(text, ImageRect(left, 0f, right, 20f))
        fun source(text: String, vararg elements: OcrElement) =
            qualityRow(text, 0, 0, 180).copy(elements = elements.toList()).liteTextSource()
        val plan = planLiteSources(listOf(
            source("コー ヒー", element("コー", 0f, 40f), element("ヒー", 42f, 82f)),
            source("1 2 3階", element("1", 0f, 10f), element("2", 11f, 21f), element("3階", 22f, 52f)),
            source("ビール ウイスキー", element("ビール", 0f, 60f), element("ウイスキー", 73f, 173f)),
            source("1 2 3階", element("1", 0f, 10f), element("2", 18f, 28f), element("3階", 36f, 66f)),
            source("カ フェ"),
        ), chinese = false)
        assertEquals(listOf("コーヒー", "123階", "ビール ウイスキー", "1 2 3階", "カ フェ"), plan.requests)
    }

    @Test fun copyAndShareNormalizeNumbersButProtectUntouchedLatinUrlsAndCpp() {
        val standalone = "  ￥１，２００  "
        val url = "https://example.com/a?x=1&y=two#section"
        val input = listOf(qualityRow(standalone, 0, 0, 120), qualityRow("  ＋ Ｃafé →", 0, 44, 100),
            qualityRow("詳しくは $url を参照。C++を使う", 0, 88, 330, block = 1))
        val plan = planLiteSources(groupParagraphs(input).map(OcrParagraph::source), chinese = false)
        assertEquals(listOf("詳しくは", "を参照。", "を使う"), plan.requests)
        assertEquals(listOf("  ¥1,200  ", "  ＋ Ｃafé →", "See $url for details.C++ is used"),
            plan.restore(listOf("See", "for details.", " is used")))
        val mixed = planLiteText(listOf("ＡＢＣ ￥１，２００"), chinese = false)
        assertEquals(listOf("ＡＢＣ ￥１，２００"), mixed.restore(emptyList()))
        val mixedJapanese = planLiteText(listOf("入口 Café ￥１，２００"), chinese = false)
        assertEquals(listOf("Entrance Café ¥1,200"), mixedJapanese.restore(listOf("Entrance")))
    }

    @Test fun copyAndShareJoinWrappedNumbersWithoutAForcedNewline() {
        for ((start, tail, expected) in listOf(Triple("1,", "200", "1,200"), Triple("￥", "１，２００", "¥1,200"))) {
            val rows = listOf(qualityRow(start, 8, 8, 40), qualityRow(tail, 8, 32, 60))
            val paragraph = groupParagraphs(rows).single()
            val plan = planLiteSources(listOf(paragraph.source), chinese = true)
            assertEquals(listOf(0, 1), paragraph.rows)
            assertEquals(emptyList<String>(), plan.requests)
            assertEquals(listOf(expected), plan.restore(emptyList()))
        }
    }

    @Test fun outputNormalizesOnlyNumberFormattingAndNeverGluesSpaces() {
        val rows = listOf(qualityRow("入場料", 8, 8, 80), qualityRow("￥９８０", 260, 8, 50),
            qualityRow("０３－１２３４－５６７８", 8, 60, 120), qualityRow("１０：００", 8, 104, 120),
            qualityRow("１ ２ ３", 8, 148, 120))
        val plan = planLiteSources(groupParagraphs(rows).map(OcrParagraph::source), chinese = false)
        assertEquals(listOf("入場料"), plan.requests)
        assertEquals(listOf("Admission ¥980", "¥980", "03-1234-5678", "10:00", "1 2 3"),
            plan.restore(listOf("Admission ￥９８０")))
    }

    @Test fun schemeLessUrlKeepsItsQueryAndFragmentEvenAfterLatinText() {
        val url = "www.example.com/path?x=1&y=two#section"
        val plan = planLiteText(listOf("詳しくは See $url を参照。"), chinese = false)
        assertEquals(listOf("詳しくは", "を参照。"), plan.requests)
        assertEquals(listOf("Details See $url here."), plan.restore(listOf("Details", "here.")))
    }

    @Test fun typedTextUsesBlankLinesRatherThanSingleLineBreaksAsParagraphBoundaries() {
        val plan = planTypedLiteText("窓を開けて\nください。\r\n \r\n次の案内。", chinese = false)
        assertEquals(listOf("窓を開けて\nください。", "次の案内。"), plan.requests)
        assertEquals("Open the window.\r\n \r\nNext notice.",
            plan.restore(listOf("Open the window.", "Next notice.")).joinToString(""))
    }
}
