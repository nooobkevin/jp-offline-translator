package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageBatchTest {
    @Test
    fun keepsNumericPricesDatesIdsAndSymbolsWithoutSkippingWords() {
        val keep = listOf("１２：３０", "￥1,100", " −￥300 ", "2026年12月3日 16:51", "AB-381", "#ab-381",
            "2026-12-03T16:51", "100円", "USD 12.50", "¥€+$=-", "%")
        val translate = listOf("Gate A", "電話 1234", "商品点数 10点", "領収書", "ミルク　￥288")
        keep.forEach { assertTrue(it, skipImageLine(it)) }
        translate.forEach { assertFalse(it, skipImageLine(it)) }
    }

    @Test
    fun capScalesWithSourceAndCountsUnicodeCodePoints() {
        assertEquals(16, imageTokenCap("駅"))
        assertEquals(48, imageTokenCap("駅".repeat(20)))
        assertEquals(imageTokenCap("駅".repeat(20)), imageTokenCap("𠮷".repeat(20)))
        assertEquals(512, imageTokenCap("駅".repeat(1_000)))
    }

    @Test
    fun parsesUtf8StreamAndPublishesCompleteLinesBeforeEnd() {
        val entries = mutableListOf<Pair<Int, String>>()
        val reader = ImageBatchReader(listOf("領収書", "商品 10点")) { index, text -> entries += index to text }
        "1. 收據\n2. 商品 10 件".encodeToByteArray().forEach { reader.accept(byteArrayOf(it)) }
        assertEquals(listOf(0 to "收據"), entries)
        assertTrue(reader.finish(false))
        assertEquals(listOf(0 to "收據", 1 to "商品 10 件"), entries)
    }

    @Test
    fun rejectsMissingExtraMisnumberedTruncatedAndNumberChangingRows() {
        val sources = List(8) { "領収書" } + "商品 10点"
        val valid = (List(8) { "${it + 1}. Receipt" } + "9. 10 items").joinToString("\n")
        val invalid = listOf(
            valid.removeSuffix("\n9. 10 items"),
            "$valid\nAnything else",
            valid.replace("9.", "8."),
            valid.replace("10 items", "11 items"),
            valid.replace("1.", "Receipt"),
        )
        for (text in invalid) {
            val parser = ImageBatchReader(sources) { _, _ -> }
            parser.accept(text.encodeToByteArray())
            assertFalse(text, parser.finish(false))
        }
        val parser = ImageBatchReader(sources) { _, _ -> }
        parser.accept(valid.encodeToByteArray())
        assertFalse(parser.finish(true))
    }

    @Test
    fun visibleLinesLeadAndRepeatedLabelsFanOutWithTheirOwnPrices() {
        val lines = listOf(line("合計　￥500", 0), line("領収書", 20), line("合計　￥250", 40))
        val viewport = ImageRect(0f, 35f, 100f, 60f)
        assertEquals(listOf(2, 0, 1), visibleFirst(lines, viewport))
        val plan = imageBatchPlan(lines, viewport)
        assertEquals(listOf(listOf("合計", "領収書")), plan.batches)
        val outputs = mutableListOf<Pair<Int, String>>()
        val result = runImageBatches(plan, Language.English, {}, { _, sink ->
            sink("1. Total\n2. Receipt".encodeToByteArray())
            false
        }) { index, text -> outputs += index to text }
        assertEquals(listOf(2 to "Total　￥250", 0 to "Total　￥500", 1 to "Receipt"), outputs)
        assertEquals(0, result.fallbackRequests)
    }

    @Test
    fun onlyRetriesBadBatchAndKeepsOneExactChinesePrefix() {
        val sources = listOf("領収書", "小計", "割引", "合計")
        val plan = imageBatchPlan(sources.mapIndexed { index, text -> line(text, index * 20) }, null)
            .copy(batches = sources.chunked(2))
        val prompts = mutableListOf<ImagePrompt>()
        val outputs = sortedMapOf<Int, String>()
        val replies = listOf("1. 收據\n2. 小計", "1. 折扣", "折扣", "合計")
        val result = runImageBatches(plan, Language.TraditionalChinese, {}, { prompt, sink ->
            val reply = replies[prompts.size]
            prompts += prompt
            sink(reply.encodeToByteArray())
            false
        }) { index, text -> outputs[index] = text }
        assertEquals(4, prompts.size)
        assertEquals(listOf(prompts.first().prefix), prompts.take(2).map { it.prefix }.distinct())
        assertEquals(listOf("割引", "合計"), prompts.drop(2).map { it.body.substringAfterLast("\n\n") })
        assertEquals(listOf("收據", "小計", "折扣", "合計"), outputs.values.toList())
        assertEquals(ImageBatchResult(1, 2, false), result)
    }

    @Test
    fun usesActualAdjacentLinesAndIncludesOnlyMatchedTerms() {
        val source = listOf("前の行", "キャンメイク アイライナー", "お預り　￥500", "後の行")
        val plan = imageBatchPlan(source.mapIndexed { index, text -> line(text, index * 20) }, null)
            .copy(batches = listOf(source.subList(1, 2) + "お預り"))
        var prompt: ImagePrompt? = null
        val result = runImageBatches(plan, Language.SimplifiedChinese, {}, { request, sink ->
            prompt = request
            sink("1. CANMAKE 眼线笔\n2. 保留".encodeToByteArray())
            false
        }, mode = ImagePromptMode.Structured) { index, text ->
            if (index == 2) assertEquals("实收　￥500", text)
        }
        assertEquals("【背景信息】\n", prompt?.prefix)
        val body = checkNotNull(prompt).body
        assertTrue(body.contains("前の行\n後の行"))
        assertTrue(body.contains("参考下面的翻译：\nお預り 翻译成 实收"))
        assertTrue(body.contains("キャンメイク 翻译成 CANMAKE"))
        assertFalse(body.contains("ロート"))
        assertEquals(0, result.fallbackBatches)
    }

    @Test
    fun rejectsMissingMiddleNumberEvenWithTheRightRowCount() {
        val parser = ImageBatchReader(listOf("駅", "改札", "出口")) { _, _ -> }
        parser.accept("1. Station\nGate\n3. Exit".encodeToByteArray())
        assertFalse(parser.finish(false))
    }

    @Test
    fun numericMismatchInStructurallyValidBatchOnlyRetriesOneRow() {
        val source = listOf("領収書", "電話 1234", "商品 5点")
        val plan = imageBatchPlan(source.mapIndexed { index, text -> line(text, index * 20) }, null)
        val replies = listOf("1. Receipt\n2. Phone 4321\n3. 5 items", "Phone 1234").iterator()
        val output = sortedMapOf<Int, String>()
        val result = runImageBatches(plan, Language.English, {}, { _, sink ->
            sink(replies.next().encodeToByteArray())
            false
        }) { index, text -> output[index] = text }
        assertEquals(listOf("Receipt", "Phone 1234", "5 items"), output.values.toList())
        assertEquals(0, result.fallbackBatches)
        assertEquals(1, result.fallbackRequests)
    }

    @Test
    fun exactReceiptTermsAndBrandsUseCanonicalTranslations() {
        val source = listOf("お預り", "お釣り", "小計", "合計", "税込", "内税", "ココカラファイン",
            "キャンメイク", "ビオレ", "肌ラボ", "ハダラボ", "ロート")
        val expected = listOf("实收", "找零", "小计", "合计", "含税", "内含税", "可开嘉来",
            "CANMAKE", "碧柔", "肌研", "肌研", "乐敦")
        assertEquals(expected, source.map { exactGlossaryTranslation(it, Language.SimplifiedChinese, true) })
        assertEquals(null, exactGlossaryTranslation("お預り", Language.SimplifiedChinese, false))
        assertEquals("Cocokara Fine", exactGlossaryTranslation("ココカラファイン", Language.English, true))
        assertEquals("可開嘉來", exactGlossaryTranslation("ココカラファイン", Language.TraditionalChinese, true))
    }

    @Test
    fun zoomAndPanCanPrioritizeTheBottomOfTheBitmap() {
        val viewport = ImageSize(100f, 100f)
        val fit = fitImage(ImageSize(100f, 100f), viewport, 2f)
        val visible = fit.visibleRect(viewport, ImagePoint(0f, -50f))
        assertEquals(ImageRect(25f, 50f, 75f, 100f), visible)
        assertEquals(listOf(1, 0), visibleFirst(listOf(line("上", 10), line("下", 60)), visible))
    }

    private fun line(text: String, top: Int) =
        OcrLine(text, 0, top, top + 8, ImageRect(0f, top.toFloat(), 100f, top + 8f).quad())
}
