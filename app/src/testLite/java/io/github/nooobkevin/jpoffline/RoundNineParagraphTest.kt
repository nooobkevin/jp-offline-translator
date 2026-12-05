package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class RoundNineParagraphTest(private val heading: String, private val label: String) {
    @Test fun labelsStaySeparateAtComparableOrIncreasingWidths() {
        fun check(firstWidth: Int, nextWidth: Int, height: Int) {
            val lines = listOf(qualityRow(heading, 8, 8, firstWidth, height),
                qualityRow(label, 8, 8 + height + height / 5, nextWidth, height))
            assertEquals("$firstWidth → $nextWidth at height $height",
                listOf(listOf(0), listOf(1)), groupParagraphs(lines).map { it.rows })
            val prose = qualityRow("見学には予約が必要です。", 8, 8 - height - height / 5, firstWidth, height)
            assertEquals("$firstWidth → $nextWidth at height $height with matching prose edge",
                listOf(listOf(0), listOf(1), listOf(2)), groupParagraphs(listOf(prose) + lines).map { it.rows })
        }
        check(120, 110, 20)
        check(70, 100, 20)
        for (height in listOf(12, 20, 40)) check(heading.length * height, label.length * height, height)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} | {1}")
        fun labels(): List<Array<String>> = listOf(
            "観覧料金|案内所", "展示案内|総合所", "営業時間|事務所", "館内案内|休憩所",
            "受付時間|案内所", "開館時間|博物館", "東京都立|図書館", "国立公園|管理所",
            "企画展示|休憩所", "常設展示|展示館", "営業時間|定休日", "禁煙|喫煙所",
            "ご案内|出口", "ご予約|窓口", "ご利用|案内", "お支払い|受付", "ご注文|受付",
            "お預かり|窓口", "お客様|受付", "お手洗い|出口", "エレベーター|出口", "シャトルバス|入口",
            "コインロッカー|窓口", "チケット|窓口", "ベビーカー|置場", "ミュージアム|ショップ",
        ).map { it.split('|').toTypedArray() }
    }
}
