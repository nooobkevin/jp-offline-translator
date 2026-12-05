package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class RoundTenParagraphTest(private val heading: String, private val label: String) {
    @Test fun narrowDirectoryLabelsDoNotProvideTheirOwnColumnEdge() {
        for (labelWidth in listOf(80, 120, 136)) {
            val rows = listOf(qualityRow(heading, 8, 8, 160), qualityRow(label, 8, 32, labelWidth))
            assertEquals("tail width $labelWidth", listOf(listOf(0), listOf(1)), groupParagraphs(rows).map { it.rows })
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} | {1}")
        fun labels(): List<Array<String>> = listOf(
            "宿泊施設|美術館", "公共施設|図書館", "市内観光|動物園", "ミュージアム|受付",
            "コインロッカー|受付", "チケット|受付", "お問い合わせ|予約",
            "インフォメーション|受付", "おみやげ|予約", "ご案内|受付", "お問い合わせ|受付時間",
        ).map { it.split('|').toTypedArray() }
    }
}
