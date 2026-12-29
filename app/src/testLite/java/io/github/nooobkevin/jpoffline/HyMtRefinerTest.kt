package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyMtRefinerTest {
    @Test fun batchPromptHoistsFixedInstructionsIntoReusablePrefix() {
        val first = buildRefineBatchPrompt(listOf("本日は休業です", "営業時間 10:00-18:00"), LiteTarget.Chinese)
        val second = buildRefineBatchPrompt(listOf("入口は右側です"), LiteTarget.Chinese)
        assertEquals(first.prefix, second.prefix)
        assertTrue(first.prefix.contains("保留所有行号"))
        assertTrue(first.body.contains("1. 本日は休業です"))
        assertTrue(first.body.contains("2. 営業時間 10:00-18:00"))
    }

    @Test fun streamingRowParserEmitsEachValidatedRowWhenNextRowIsComplete() {
        val emitted = mutableListOf<Pair<Int, String>>()
        val parser = StreamingRowParser(listOf("星見図書館", "入館料：￥1,280", "入口は右側です。")) { idx, text ->
            emitted.add(idx to text)
        }
        parser.append("1. 星见图书馆\n2. 入场费".encodeToByteArray())
        assertTrue(emitted.isEmpty())
        parser.append("：￥1,280\n".encodeToByteArray())
        assertEquals(listOf(0 to "星见图书馆"), emitted)
        parser.append("3. 入口在右侧。\n".encodeToByteArray())
        assertEquals(listOf(0 to "星见图书馆", 1 to "入场费：￥1,280"), emitted)
        parser.finish()
        assertEquals(listOf(0 to "星见图书馆", 1 to "入场费：￥1,280", 2 to "入口在右侧。"), emitted)
    }

    @Test fun streamingRowParserRejectsRowWithCorruptedDigits() {
        val emitted = mutableListOf<Pair<Int, String>>()
        val parser = StreamingRowParser(listOf("入館料：￥1,280")) { idx, text ->
            emitted.add(idx to text)
        }
        parser.append("1. 入场费：￥9,999\n".encodeToByteArray())
        parser.finish()
        assertTrue(emitted.isEmpty())
        assertFalse(digitsCompatible("入館料：￥1,280", "入场费：￥9,999"))
        assertTrue(digitsCompatible("入館料：￥1,280", "入场费：￥1,280"))
    }

    @Test fun slowProgressOverlayCannotReplaceFinalOverlay() = runBlocking {
        withTimeout(5_000) {
            val renderingProgress = CompletableDeferred<Unit>()
            val releaseProgress = CompletableDeferred<Unit>()
            val finishedInference = CompletableDeferred<Unit>()
            val partial = RefineUpdate(listOf("入口在這裡", "初稿"), RefineStage.Refining(1, 2))
            val final = RefineUpdate(listOf("入口在這裡", "請往右"), RefineStage.Refined)
            val published = mutableListOf<RefineUpdate>()
            val operation = launch {
                publishRefineUpdates(publish = {
                    if (it == partial) {
                        renderingProgress.complete(Unit)
                        releaseProgress.await()
                    }
                    published += it
                }) { progress ->
                    progress(partial)
                    renderingProgress.await()
                    progress(RefineUpdate(final.requests, RefineStage.Refining(2, 2)))
                    finishedInference.complete(Unit)
                    final
                }
            }
            finishedInference.await()
            assertTrue(published.isEmpty())
            releaseProgress.complete(Unit)
            operation.join()
            assertEquals(listOf(partial, final), published)
        }
    }

    @Test fun noValidatedRowsFailsInsteadOfReportingRefined() {
        val parser = StreamingRowParser(listOf("入館料 100 円")) { _, _ -> error("Invalid row accepted") }
        parser.append("1. 入場費 200 日圓".encodeToByteArray())
        val done = parser.finish().count { it != null }
        assertTrue(completedRefineStage(done, 1, hitLimit = false, interrupted = false) is RefineStage.Failed)
    }

    @Test fun missingRowsLimitsAndInterruptionDoNotReportFullRefinement() {
        assertEquals(RefineStage.Partial(1, 2), completedRefineStage(1, 2, hitLimit = false, interrupted = false))
        assertEquals(RefineStage.Partial(2, 2), completedRefineStage(2, 2, hitLimit = true, interrupted = false))
        assertEquals(RefineStage.Partial(2, 2), completedRefineStage(2, 2, hitLimit = false, interrupted = true))
        assertEquals(RefineStage.Refined, completedRefineStage(2, 2, hitLimit = false, interrupted = false))
    }

    @Test fun truncatedBatchKeepsOnlyRowsAlreadyValidated() {
        val parser = StreamingRowParser(listOf("入口はこちら", "お帰りは右へ")) { _, _ -> }
        parser.append("1. 請由此進入\n2. 離開請\n".encodeToByteArray())
        assertEquals(listOf("請由此進入", null), parser.finish(acceptTail = false))
    }

    @Test fun chunkRefineItemsRespectsCharAndItemLimits() {
        val items = (0 until 10).map { HyMtBatchItem(it, "テスト文$it") }
        val chunks = chunkRefineItems(items, maxChars = 420, maxItems = 4)
        assertEquals(listOf(4, 4, 2), chunks.map { it.size })
    }

    @Test fun wholeParagraphRefinePlanKeepsMixedJapaneseLatinIntact() {
        val paragraphs = listOf(
            "無料Wi-Fiをご利用ください",
            "PayPay使えます",
            "JR東京駅まで徒歩5分",
            "本日のAランチ ￥1,280",
        ).mapIndexed { index, text ->
            OcrParagraph(
                OcrLine(text, 0, index * 20, index * 20 + 16, ImageRect(0f, (index * 20).toFloat(), 160f, (index * 20 + 16).toFloat()).quad()),
                listOf(index),
                vertical = false,
            )
        }
        val plan = buildHyMtRefinePlan(paragraphs)
        assertEquals(
            listOf("無料Wi-Fiをご利用ください", "PayPay使えます", "JR東京駅まで徒歩5分", "本日のAランチ ¥1,280"),
            plan.items.map(HyMtBatchItem::source),
        )
        assertEquals(listOf(0, 1, 2, 3), plan.paragraphToRequest)
    }

    @Test fun pureLatinAndNumericParagraphsStayUntouchedInHyMtPlan() {
        val paragraphs = listOf("Weekend tour", "￥1,280", "11:00-21:00", "入口はこちら").mapIndexed { index, text ->
            OcrParagraph(
                OcrLine(text, 0, index * 20, index * 20 + 16, ImageRect(0f, (index * 20).toFloat(), 160f, (index * 20 + 16).toFloat()).quad()),
                listOf(index),
                vertical = false,
            )
        }
        val plan = buildHyMtRefinePlan(paragraphs)
        assertEquals(listOf("入口はこちら"), plan.items.map(HyMtBatchItem::source))
        assertEquals(listOf(null, null, null, 0), plan.paragraphToRequest)
    }

    @Test fun digitsCompatibleHandlesCommasAndFullWidthDigits() {
        assertTrue(digitsCompatible("入館料：￥1,280", "入场费：￥1280"))
        assertTrue(digitsCompatible("１０時３０分", "10点30分"))
        assertTrue(digitsCompatible("合計 12,345円", "合计 12345日元"))
        assertFalse(digitsCompatible("入館料：￥1,280", "入场费：￥1,980"))
    }

    @Test fun traditionalChineseAndReversePoliteJapanesePromptsMatchOfficialTemplates() {
        val tcBatch = buildRefineBatchPrompt(listOf("星見図書館"), LiteTarget.TraditionalChinese)
        assertTrue(tcBatch.body.contains("请结合背景信息将以下文本翻译为繁体中文。"))
        val tcPlain = buildPlainTextRefinePrompt("星見図書館", LiteTarget.TraditionalChinese)
        assertEquals("将以下文本翻译为繁体中文，注意只需要输出翻译后的结果，不要额外解释：", tcPlain.prefix)
        val enPlain = buildPlainTextRefinePrompt("星見図書館", LiteTarget.English)
        assertEquals("Translate the following text into English. Note that you should only output the translated result without any additional explanation:", enPlain.prefix)
        val cjkPolite = buildReverseJapanesePrompt("請問這道菜有含花生嗎？", polite = true)
        assertEquals("请将以下文本翻译为日语。\n注意翻译的风格要严格符合【礼貌】", cjkPolite.prefix)
        val enPolite = buildReverseJapanesePrompt("Where is the station?", polite = true)
        assertEquals("Please translate the following text into Japanese. Note that the translation style must strictly conform to [polite]:", enPolite.prefix)
    }

    @Test fun splitPlainTextChunksRespectsParagraphsAndByteLimit() {
        val text = "これは最初の文です。これは二番目の文です。\n\n次の段落です。もう少し長い説明が続きます。"
        val chunks = splitPlainTextChunks(text, byteLimit = 45)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.encodeToByteArray().size <= 45 })
    }

    @Test fun pureHyMtRestoreMarksUnrefinedRowsUntranslatedToKeepPhotoClear() {
        val paragraphs = listOf("入口はこちら", "お帰りは右へ").mapIndexed { index, text ->
            OcrParagraph(
                OcrLine(text, 0, index * 20, index * 20 + 16, ImageRect(0f, (index * 20).toFloat(), 160f, (index * 20 + 16).toFloat()).quad()),
                listOf(index),
                vertical = false,
            )
        }
        val plan = buildHyMtRefinePlan(paragraphs)
        val (texts, hasTranslation) = plan.restore(listOf("請從這裡進入", null), emptyList(), emptyList())
        assertEquals(listOf("請從這裡進入", "お帰りは右へ"), texts)
        assertEquals(listOf(true, false), hasTranslation)
    }

    @Test fun cancelStageAtZeroRestoresDraftInsteadOfFailure() {
        assertEquals(RefineStage.Draft, cancelledRefineStage(0, 4, hasDraft = true))
        assertEquals(RefineStage.Idle, cancelledRefineStage(0, 4, hasDraft = false))
        assertEquals(RefineStage.Partial(2, 4), cancelledRefineStage(2, 4, hasDraft = true))
    }

    @Test fun liteInferenceTrimDefersUnloadUntilActiveOperationEnds() {
        val trim = LiteInferenceTrim()
        trim.begin()
        assertFalse(trim.request())
        assertTrue(trim.end())
        assertTrue(trim.request())
    }
}
