package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrLayoutTest {
    private val page = ImageSize(600f, 520f)

    private fun row(text: String, x: Int, y: Int, width: Int, block: Int = 0) =
        OcrLine(text, x, y, y + 20, ImageRect(x.toFloat(), y.toFloat(), (x + width).toFloat(),
            (y + 20).toFloat()).quad(), block)

    @Test fun discardsEdgeLeakageButKeepsInColumnFragmentsAndPrices() {
        val anchors = listOf(row("この場所でお待ちください。", 125, 90, 310),
            row("受付は建物の中央にあります。", 124, 125, 325),
            row("詳細は担当者までご確認ください。", 121, 160, 340))
        val kept = listOf(row("入口", 122, 200, 30), row("￥980", 333, 230, 70), row("12:00", 162, 260, 100))
        val leakage = listOf(row("例、", 2, 85, 29, 1), row("18:00", 23, 300, 58, 1),
            row("隣にある文章の一部です", 0, 330, 80, 1))
        assertEquals((anchors + kept).map(OcrLine::text),
            layoutOcr(anchors + kept + leakage, page).map { it.line.text })
        assertEquals(leakage.size, layoutOcr(leakage, page).size)
    }

    @Test fun groupsWrappedParagraphIntoCoveringBoxButLeavesHeadingsAndReceiptsIntact() {
        val lines = listOf(row("ご案内", 120, 10, 70), row("参加される皆さまへのお知らせは", 120, 38, 290),
            row("受付にも掲示します。", 123, 65, 200), row("￥450", 120, 93, 60), row("14:30", 120, 120, 76),
            row("・資料を配布します", 120, 147, 240))
        val units = layoutOcr(lines, page)
        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3), listOf(4), listOf(5)), units.map(OcrUnit::rows))
        assertEquals(2, units[1].line.sourceRows)
        assertEquals(ImageRect(120f, 38f, 410f, 85f), units[1].line.region?.bounds)
        assertTrue(units.flatMap(OcrUnit::rows) == lines.indices.toList())
        val plan = imageBatchPlan(units.map(OcrUnit::line), null)
        assertEquals(mapOf(2 to "￥450", 3 to "14:30"), plan.untouched)
    }

    @Test fun overlappingDuplicatesAreRemovedButRepeatedPricesStay() {
        val label = row("参加者への連絡です。", 120, 10, 240)
        val price = row("￥500", 120, 40, 60)
        assertEquals(listOf(label.text, price.text, price.text),
            layoutOcr(listOf(label, label, price, price), page).map { it.line.text })
    }

    @Test fun onlyCorrectsIsolatedExtensionGlyphInUnambiguousContext() {
        assertEquals("内線番号「9」", correctOcrText("内線番号「g」"))
        assertEquals("重量 g、内線 gold", correctOcrText("重量 g、内線 gold"))
    }
}
