package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageBatchTest {
    @Test
    fun independentRowsShareInstructionsButPreserveOrderAndRejectChangedDigits() {
        val sources = listOf("お支払いは現金のみ", "営業時間 9:00〜20:00", "100円")
        val plan = imageBatchPlan(sources.mapIndexed { index, text -> line(text, index) }, null)
        val outputs = mutableMapOf<Int, String>()
        val result = runImageBatches(plan, Language.SimplifiedChinese, {}, { _, _ ->
            error("Unexpected whole-page inference")
        }, independent = { prompts, publish ->
            assertEquals(2, prompts.size)
            assertTrue(prompts.all { it.prefix == imageLinePrefix(Language.SimplifiedChinese) })
            assertEquals(sources.take(2), prompts.map { it.body })
            publish(1, "营业时间 8:00〜20:00", false)
            publish(0, "仅限现金支付", false)
        }) { index, text -> outputs[index] = text }
        assertEquals(1, result.keptOriginal)
        assertEquals(mapOf(0 to "仅限现金支付", 1 to sources[1], 2 to sources[2]), outputs)
    }

    @Test
    fun independentPlannerBoundsWidthAndLongPromptCapacity() {
        val short = List(19) { ImagePrompt("prefix", "line", 16) }
        assertEquals(listOf(8, 8, 3), imageLineGroups(short) { it }.map { it.size })
        val long = List(8) { ImagePrompt("prefix", "駅".repeat(252), 512) }
        assertEquals(listOf(3, 3, 2), imageLineGroups(long) { it }.map { it.size })
    }

    @Test
    fun wideCopyBudgetsSharedPrefixOnceButStillBoundsBodyAndCap() {
        val short = List(19) { ImagePrompt("a".repeat(260), "line", 16) }
        assertEquals(listOf(14, 5), imageLineGroups(short, 16) { it }.map { it.size })
        assertEquals(listOf(16, 3), imageLineGroups(short, 16, copyPrefix = true) { it }.map { it.size })
        val long = List(8) { ImagePrompt("a".repeat(220), "駅".repeat(252), 512) }
        assertEquals(listOf(3, 3, 2), imageLineGroups(long, 16, copyPrefix = true) { it }.map { it.size })
    }

    @Test
    fun keepsNumericPricesDatesIdsAndSymbolsWithoutSkippingWords() {
        val keep = listOf("１２：３０", "￥1,100", " −￥300 ", "2026年12月3日 16:51", "AB-381", "#ab-381",
            "2026-12-03T16:51", "100円", "USD 12.50", "¥€+$=-", "%", "Gate A", "12:00–14:30")
        val translate = listOf("案内 A", "電話 1234", "商品点数 10点", "領収書", "ミルク　￥288")
        keep.forEach { assertTrue(it, skipImageLine(it)) }
        translate.forEach { assertFalse(it, skipImageLine(it)) }
    }

    @Test
    fun capScalesWithSourceAndCountsUnicodeCodePoints() {
        assertEquals(16, imageTokenCap("駅"))
        assertEquals(48, imageTokenCap("駅".repeat(20)))
        assertEquals(imageTokenCap("駅".repeat(20)), imageTokenCap("𠮷".repeat(20)))
        assertEquals(512, imageTokenCap("駅".repeat(1_000)))
        assertEquals(38, imageTokenCap("駅".repeat(20), Language.SimplifiedChinese))
    }

    @Test
    fun latinRowCopiesItsTrailingAmountWithoutAnInferenceRequest() {
        val row = "Sample item　￥1,280"
        val plan = imageBatchPlan(listOf(line(row, 0)), null)
        val retained = mutableListOf<String>()
        val result = runImageBatches(plan, Language.SimplifiedChinese, {}, { _, _ ->
            error("A Latin-only receipt row should not need inference")
        }) { _, output -> retained += output }
        assertEquals(listOf(row), retained)
        assertEquals("　￥1,280", imageTrailingAmount(retained.single()))
        assertEquals(0, result.initialRequests)
    }

    @Test
    fun parsesUtf8StreamAndStreamsEachValidatedRowWhenNextRowArrives() {
        val entries = mutableListOf<Pair<Int, String>>()
        val reader = ImageBatchReader(listOf("領収書", "商品 10点")) { index, text -> entries += index to text }
        "1. 收據\n".encodeToByteArray().forEach { reader.accept(byteArrayOf(it)) }
        assertTrue(entries.isEmpty())
        "2. 商品 10 件\n".encodeToByteArray().forEach { reader.accept(byteArrayOf(it)) }
        assertEquals(listOf(0 to "收據"), entries)
        assertEquals(emptyList<Int>(), reader.finish(false))
        assertEquals(listOf(0 to "收據", 1 to "商品 10 件"), entries)
    }

    @Test
    fun streamsPreviousRowOnlyAfterNextNumberedRowCompletes() {
        val entries = mutableListOf<Pair<Int, String>>()
        val reader = ImageBatchReader(listOf("領収書", "合計", "商品 10点")) { index, text -> entries += index to text }
        reader.accept("1. 收據\n".encodeToByteArray())
        assertTrue(entries.isEmpty())
        reader.accept("2. 合計\n".encodeToByteArray())
        assertEquals(listOf(0 to "收據"), entries)
        reader.accept("3. 商品 10 件".encodeToByteArray())
        assertEquals(listOf(0 to "收據"), entries)
        assertEquals(emptyList<Int>(), reader.finish(false))
        assertEquals(listOf(0 to "收據", 1 to "合計", 2 to "商品 10 件"), entries)
    }

    @Test
    fun findsMissingAmbiguousTruncatedAndNumberChangingRows() {
        val sources = List(8) { "領収書" } + "商品 10点"
        val valid = (List(8) { "${it + 1}. Receipt" } + "9. 10 items").joinToString("\n")
        val invalid = listOf(
            valid.removeSuffix("\n9. 10 items") to listOf(8),
            "$valid\nAnything else" to listOf(8),
            valid.replace("9.", "8.") to listOf(7, 8),
            valid.replace("10 items", "11 items") to listOf(8),
            valid.replace("1.", "Receipt") to listOf(0),
        )
        for ((text, expected) in invalid) {
            val parser = ImageBatchReader(sources) { _, _ -> }
            parser.accept(text.encodeToByteArray())
            assertEquals(expected, parser.finish(false))
        }
        val parser = ImageBatchReader(sources) { _, _ -> }
        parser.accept(valid.encodeToByteArray())
        assertEquals(listOf(8), parser.finish(true))
    }

    @Test
    fun visibleLinesLeadAndRepeatedLabelsFanOutWithTheirOwnPrices() {
        val lines = listOf(line("合計　￥500", 0), line("領収書", 20), line("合計　￥250", 40))
        val viewport = ImageRect(0f, 35f, 100f, 60f)
        assertEquals(listOf(2, 0, 1), visibleFirst(lines, viewport))
        val plan = imageBatchPlan(lines, viewport)
        assertEquals(listOf("合計", "領収書"), plan.copies.keys.toList())
        val outputs = mutableListOf<Pair<Int, String>>()
        val result = runImageBatches(plan, Language.English, {}, { _, sink ->
            sink("1. Total\n2. Receipt".encodeToByteArray())
            false
        }) { index, text -> outputs += index to text }
        assertEquals(listOf(2 to "Total　￥250", 0 to "Total　￥500", 1 to "Receipt"), outputs)
        assertEquals(1, result.initialRequests)
        assertEquals(0, result.fallbackRequests)
    }

    @Test
    fun retriesOnlyUnalignedRowsTogetherAndUsesTheOfficialTemplate() {
        val sources = listOf("駅", "改札", "出口", "入口")
        val plan = imageBatchPlan(sources.mapIndexed { index, text -> line(text, index * 20) }, null)
        val prompts = mutableListOf<ImagePrompt>()
        val outputs = sortedMapOf<Int, String>()
        val replies = listOf("4. 入口\n1. 車站", "1. 驗票口\n2. 出口")
        val result = runImageBatches(plan, Language.TraditionalChinese, {}, { prompt, sink ->
            val reply = replies[prompts.size]
            prompts += prompt
            sink(reply.encodeToByteArray())
            false
        }) { index, text -> outputs[index] = text }
        assertEquals(2, prompts.size)
        assertEquals("【背景信息】\n相邻编号行来自同一张图片。\n保留所有行号，逐行翻译，不要合并或添加行。 未知的品牌名请保留原文。\n", prompts.first().prefix)
        val firstPrompt = prompts.first()
        assertTrue((firstPrompt.prefix + firstPrompt.body).contains("\n\n请结合背景信息将以下文本翻译为繁体中文。\n\n【待翻译文本】\n"))
        assertEquals("1. 改札\n2. 出口", prompts.last().body.substringAfterLast("【待翻译文本】\n"))
        assertEquals(listOf("車站", "驗票口", "出口", "入口"), outputs.values.toList())
        assertEquals(ImageBatchResult(1, 1, 2, false), result)
    }

    @Test
    fun findsLargestFittingChunksWhenWholePhotoDoesNotFit() {
        val plan = imageBatchPlan(List(7) { index -> line("駅 $index", index * 20) }, null)
        val sizes = mutableListOf<Int>()
        val result = runImageBatches(plan, Language.English, {}, translate = { request, sink ->
            val rows = request.body.substringAfterLast("[Source Text]\n").lines()
            sizes += rows.size
            sink(rows.joinToString("\n") { it.replace("駅", "Station") }.encodeToByteArray())
            false
        }, fits = { it.body.substringAfterLast("[Source Text]\n").lines().size <= 3 }) { _, _ -> }
        assertEquals(listOf(3, 3, 1), sizes)
        assertEquals(ImageBatchResult(3, 0, 0, false), result)
    }

    @Test
    fun unalignedPhotoNeverFallsBackToAFullPerLineRerun() {
        val plan = imageBatchPlan(List(5) { line("駅 $it", it * 20) }, null)
        val outputs = sortedMapOf<Int, String>()
        val result = runImageBatches(plan, Language.English, {}, { _, _ -> false }) { index, text ->
            outputs[index] = text
        }
        assertEquals(plan.originals, outputs)
        assertEquals(ImageBatchResult(1, 1, 5, false, 5), result)
    }

    @Test
    fun usesActualAdjacentLinesAndIncludesOnlyMatchedTerms() {
        val source = listOf("前の行", "キャンメイク アイライナー", "お預り　￥500", "後の行")
        val plan = imageBatchPlan(source.mapIndexed { index, text -> line(text, index * 20) }, ImageRect(0f, 15f, 100f, 52f))
        var prompt: ImagePrompt? = null
        val result = runImageBatches(plan, Language.SimplifiedChinese, {}, { request, sink ->
            if (prompt == null) {
                prompt = request
                sink("1. CANMAKE 眼线笔\n2. 保留".encodeToByteArray())
            } else sink("1. 前一行\n2. 后一行".encodeToByteArray())
            false
        }, mode = ImagePromptMode.Structured,
            fits = { it.body.substringAfterLast("【待翻译文本】\n").lines().size <= 2 }) { index, text ->
            if (index == 2) assertEquals("实收　￥500", text)
        }
        val request = checkNotNull(prompt)
        assertTrue(request.prefix.startsWith("【背景信息】\n"))
        val body = request.body
        assertTrue(body.contains("前の行\n後の行"))
        assertTrue(body.contains("参考下面的翻译：\nお預り 翻译成 实收"))
        assertTrue(body.contains("キャンメイク 翻译成 CANMAKE"))
        assertFalse(body.contains("ロート"))
        assertEquals(0, result.fallbackRows)
    }

    @Test
    fun rejectsMissingMiddleNumberEvenWithTheRightRowCount() {
        val entries = mutableListOf<Pair<Int, String>>()
        val parser = ImageBatchReader(listOf("駅", "改札", "出口")) { index, text -> entries += index to text }
        parser.accept("1. Station\n".encodeToByteArray())
        assertTrue(entries.isEmpty())
        parser.accept("Gate\n3. Exit".encodeToByteArray())
        assertEquals(listOf(0, 1), parser.finish(false))
        assertEquals(listOf(2 to "Exit"), entries)
    }

    @Test
    fun continuationAndDuplicateRowsAreNeverPublishedBeforeRetryOrKeep() {
        val plan = imageBatchPlan(listOf(line("改札", 0), line("入口", 20), line("出口", 40)), null)
        val replies = listOf("1. Ticket\nsplit gate\n2. Entrance\n3. Exit\n2. Duplicate", "1. Ticket gate").iterator()
        val entries = mutableListOf<Pair<Int, String>>()
        val result = runImageBatches(plan, Language.English, {}, { _, sink ->
            sink(replies.next().encodeToByteArray())
            false
        }) { index, text -> entries += index to text }
        assertTrue(entries.none { it.first == 0 && it.second == "Ticket" })
        val finalRows = linkedMapOf<Int, String>()
        entries.forEach { (index, text) -> finalRows[index] = text }
        assertEquals(mapOf(0 to "Ticket gate", 1 to "入口", 2 to "Exit"), finalRows)
        assertEquals(ImageBatchResult(1, 1, 2, false, 1), result)
    }

    @Test
    fun truncatedContinuationInvalidatesItsRowButTruncatedNumberedRowDoesNot() {
        for ((tail, missing) in listOf("split tex" to listOf(0, 1), "2." to listOf(1))) {
            val entries = mutableListOf<Int>()
            val reader = ImageBatchReader(listOf("改札", "出口")) { index, _ -> entries += index }
            reader.accept("1. Ticket\n$tail".encodeToByteArray())
            assertEquals(missing, reader.finish(true))
            assertEquals((0..1).filterNot(missing::contains), entries)
        }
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
        assertEquals(1, result.fallbackRows)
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

    @Test
    fun customTermsAndRepeatedUnknownKatakanaUseTerminologyTemplateAndStayConsistent() {
        val custom = imageTerminology(
            "zh-Hans\tアルパインロッジ\tAlpine Lodge\nzh-Hans\tbad\t123\nzh-Hant\t無視\tIgnored",
            Language.SimplifiedChinese,
        )
        val lines = listOf("アルパインロッジのご案内", "アルパインロッジの温泉", "フラワーステーション東口", "フラワーステーション西口")
            .mapIndexed { index, text -> line(text, index * 20) }
        val prompts = mutableListOf<ImagePrompt>()
        val outputs = sortedMapOf<Int, String>()
        val replies = listOf(
            "1. Alpine Lodge指南\n2. 阿尔派温泉\n3. フラワーステーション东口\n4. フラワーステーション西口",
            "Alpine Lodge的温泉",
        )
        val result = runImageBatches(imageBatchPlan(lines, null), Language.SimplifiedChinese, {}, { prompt, sink ->
            val reply = replies[prompts.size]
            prompts += prompt
            sink(reply.encodeToByteArray())
            false
        }, customTerms = custom) { index, value -> outputs[index] = value }
        assertEquals(listOf("Alpine Lodge"), custom.map(GlossaryMatch::translation))
        assertEquals("参考下面的翻译：\n", prompts.first().prefix)
        assertTrue(prompts.first().body.contains("アルパインロッジ 翻译成 Alpine Lodge"))
        assertTrue(prompts.first().body.contains("フラワーステーション 翻译成 フラワーステーション"))
        assertEquals(listOf("Alpine Lodge指南", "Alpine Lodge的温泉",
            "フラワーステーション东口", "フラワーステーション西口"), outputs.values.toList())
        assertEquals(1, result.fallbackRequests)
        assertEquals(0, result.keptOriginal)
    }

    private fun line(text: String, top: Int) =
        OcrLine(text, 0, top, top + 8, ImageRect(0f, top.toFloat(), 100f, top + 8f).quad())
}
