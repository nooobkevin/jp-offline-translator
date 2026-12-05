package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteQualityTest {
    @Test fun syntheticCasesMatchGroupingMtRequestsAndRestoration() {
        for (case in syntheticQualityCases) {
            val groups = groupParagraphs(case.lines)
            val plan = planLiteText(groups.map { it.line.text }, chinese = true)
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
        assertEquals("コーヒーは100~200円", normalizeJapaneseOcr("ｺｰ ﾋｰは１００〜２００円"))
        assertEquals("第1 2区画", normalizeJapaneseOcr("第1 2区画"))
    }

    @Test fun hospitalityGlossaryUsesKnownLabelsOnly() {
        val terms = linkedMapOf("号室" to "房间", "お名前:" to "姓名:", "様" to "贵宾", "清掃" to "清洁",
            "営業時間" to "营业时间", "フロント" to "前台", "チェックイン" to "入住登记",
            "チェックアウト" to "退房", "禁煙" to "禁止吸烟", "定休日" to "固定休息日",
            "受付" to "接待处", "注意" to "注意", "営業時間: 9:30~17:00" to "营业时间: 9:30~17:00")
        val plan = planLiteText(terms.keys.toList(), chinese = true)
        assertTrue(plan.requests.isEmpty())
        assertEquals(terms.values.toList(), plan.restore(emptyList()))
        assertTrue(plan.units.all { it.single().glossary })
        assertEquals(listOf("受付係がご案内します。"), planLiteText(listOf("受付係がご案内します。"), true).requests)
        assertEquals(terms.keys.toList(), planLiteText(terms.keys.toList(), chinese = false).requests)
    }

    @Test fun reflowDoesNotPaintOverIndependentLatinOrPriceRows() {
        val input = syntheticQualityCases.first()
        val groups = groupParagraphs(input.lines)
        val plan = planLiteText(groups.map { it.line.text }, chinese = true)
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
}
