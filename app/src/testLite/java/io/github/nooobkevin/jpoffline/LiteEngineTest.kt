package io.github.nooobkevin.jpoffline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteEngineTest {
    private class Backend : LiteBackend {
        val installed = mutableSetOf<LanguagePack>()
        val downloads = mutableListOf<LanguagePack>()
        var fail = false
        var translated = emptyList<String>()
        override suspend fun downloaded() = installed.toSet()
        override suspend fun download(pack: LanguagePack) {
            downloads += pack
            check(!fail)
            installed += pack
        }
        override suspend fun translate(target: LiteTarget, lines: List<String>): List<String> {
            translated = lines
            return lines.map { "translated:$it" }
        }
    }

    @Test fun firstSupportingEngineWins() {
        val mlKit = MlKitEngine(Backend())
        val notSupported = BergamotEngine()
        assertSame(mlKit, selectTranslationEngine(listOf(notSupported, mlKit), LiteTarget.Chinese))
        assertNull(selectTranslationEngine(listOf(notSupported), LiteTarget.English))
    }

    @Test fun onlyExplicitDownloadTransitionsFromMissingToReady() = runBlocking {
        val backend = Backend()
        val statuses = mutableListOf(packStatus(backend.downloaded(), LanguagePack.Chinese))
        downloadPack(LanguagePack.Chinese, backend, { -1 }, { statuses += it })
        assertEquals(listOf(PackStage.Missing, PackStage.Downloading, PackStage.Ready), statuses.map { it.stage })
        assertEquals(listOf(LanguagePack.Chinese), backend.downloads)
    }

    @Test fun downloadFailureIsRetryableAndReportsOnlyAnErrorCode() = runBlocking {
        val backend = Backend().apply { fail = true }
        val statuses = mutableListOf<PackStatus>()
        downloadPack(LanguagePack.Chinese, backend, { 17 }, { statuses += it })
        assertEquals(listOf(PackStatus(PackStage.Downloading), PackStatus(PackStage.Failed, 17)), statuses)
        assertFalse(LanguagePack.Chinese in backend.downloaded())
        backend.fail = false
        downloadPack(LanguagePack.Chinese, backend, { 17 }, { statuses += it })
        assertEquals(PackStatus(PackStage.Ready), statuses.last())
    }

    @Test fun translationRefusesMissingPacksWithoutDownloading() = runBlocking {
        val backend = Backend().apply { installed += LanguagePack.Japanese }
        val engine = MlKitEngine(backend)
        assertEquals(setOf(LanguagePack.Japanese), engine.prepare(LiteTarget.Chinese))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { engine.translate(LiteInput(LiteTarget.Chinese, listOf("架空"))) }
        }
        assertEquals(emptyList<LanguagePack>(), backend.downloads)
        assertEquals(emptyList<String>(), backend.translated)
    }

    @Test fun translationKeepsBlockOrderAndDeduplicatesCallsWithoutDownloading() = runBlocking {
        val backend = Backend().apply { installed += LanguagePack.Japanese }
        val result = MlKitEngine(backend).translate(LiteInput(LiteTarget.English, listOf("最初", "", "次", "最初")))
        assertEquals(listOf("最初", "次"), backend.translated)
        assertEquals(listOf("translated:最初", "", "translated:次", "translated:最初"), result.lines)
        assertEquals(emptyList<LanguagePack>(), backend.downloads)
    }

    @Test fun preparedTranslationNeverSendsProtectedSpansOrLocalGlossaryToBackend() = runBlocking {
        val backend = Backend()
        val engine = MlKitEngine(backend)
        val plan = planLiteText(listOf("情報 Café A-10", "清掃", "Information", "情報"), chinese = true)
        assertEquals(listOf("translated:情報 Café A-10", "清洁", "Information", "translated:情報"),
            engine.translatePrepared(LiteTarget.Chinese, plan).lines)
        assertEquals(listOf("情報"), backend.translated)
        val local = planLiteText(listOf("お名前", "Guest name"), chinese = true)
        assertEquals(listOf("姓名", "Guest name"), engine.translatePrepared(LiteTarget.Chinese, local).lines)
        assertEquals(listOf("情報"), backend.translated)
        assertTrue(backend.downloads.isEmpty())
    }

    @Test fun partialRefinementKeepsMlKitDraftForUnrefinedSpansInMixedParagraphs() = runBlocking {
        val plan = LiteTextPlan(listOf(
            listOf(LiteSpan("入口はこちら", send = true), LiteSpan(" Café ", verbatim = true),
                LiteSpan("お帰りは右へ", send = true)),
            listOf(LiteSpan("お帰りは右へ", send = true)),
        ))
        val backend = object : LiteBackend by Backend() {
            override suspend fun translate(target: LiteTarget, lines: List<String>): List<String> {
                assertEquals(listOf("入口はこちら", "お帰りは右へ"), lines)
                return listOf("入口在這裡", "離開請往右")
            }
        }
        val draft = MlKitEngine(backend).translatePrepared(LiteTarget.Chinese, plan)
        val merged = draft.requestTranslations.toMutableList()
        assertEquals(draft.lines, plan.restore(merged))
        merged[0] = "請由此進入"
        assertEquals(listOf("請由此進入 Café 離開請往右", "離開請往右"), plan.restore(merged))
    }

    @Test fun cancellingPackWorkDoesNotReportFailure() {
        val statuses = mutableListOf<PackStatus>()
        val backend = object : LiteBackend by Backend() {
            override suspend fun download(pack: LanguagePack) { throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { downloadPack(LanguagePack.Chinese, backend, { -1 }) { statuses += it } }
        }
        assertEquals(listOf(PackStatus(PackStage.Downloading)), statuses)
    }

    @Test fun boundedRequestsPreserveOrderEvenWithDifferentCompletionTimes() = runBlocking {
        var active = 0
        var peak = 0
        val blocks = (0..11).toList()
        val output = translateBlocks(blocks, 4) { block ->
            active++
            peak = maxOf(peak, active)
            delay((4 - block % 4).toLong())
            active--
            block * 3
        }
        assertEquals(4, peak)
        assertEquals(blocks.map { it * 3 }, output)
        assertEquals(translateBlocks(blocks, 1) { it * 3 }, output)
    }

    @Test fun freeWorkerStartsNextBlockBeforeSlowFirstBlockFinishes() = runBlocking {
        val laterStarted = CompletableDeferred<Unit>()
        val blocks = listOf("架空一", "架空二", "架空三", "架空四", "架空五")
        val parallel = withTimeout(5_000) {
            translateBlocks(blocks, 4) { block ->
                if (block == blocks.first()) laterStarted.await()
                if (block == blocks.last()) laterStarted.complete(Unit)
                "translated:$block"
            }
        }
        assertEquals(translateBlocks(blocks, 1) { "translated:$it" }, parallel)
    }

    @Test fun workersPreserveNullableResults() = runBlocking {
        val blocks = listOf("架空一", "", "架空二")
        val serial = translateBlocks(blocks, 1) { it.ifEmpty { null } }
        assertEquals(listOf("架空一", null, "架空二"), serial)
        assertEquals(serial, translateBlocks(blocks, 4) { it.ifEmpty { null } })
    }

    @Test fun benchmarkAndProbeTsvOnlyHaveNumericData() {
        val rows = listOf(
            LiteBenchmarkRow(1, 1, true, LiteTrial.Capture, 3, 10, 25, 37, true,
                LiteStages(401, 730, 200, 19, 25, 10, 54, 1600, 900, 478, 10, 2, 1, 3)),
            LiteBenchmarkRow(1, 2, false, LiteTrial.NewClient, 0, 0, -1, 4, false),
        )
        val lines = rows.liteTsv().lines()
        assertTrue(lines.first().startsWith("engine\t"))
        assertEquals("1\t1\t1\t-1\t3\t10\t25\t37\t1\t401\t730\t200\t19\t25\t10\t54\t1600\t900\t478\t10\t4\t2\t1\t3", lines[1])
        assertEquals("trial", lines.first().split('\t')[3])
        assertEquals("0", lines[2].split('\t')[3])
        assertEquals("new client", LiteTrial.NewClient.label)
        assertEquals(listOf(-1, 0, 1, 2), LiteTrial.entries.map(LiteTrial::code))
        assertEquals(listOf("4", "-1", "-1", "-1"), lines[2].split('\t').takeLast(4))
        assertTrue(lines.drop(1).all { it.split('\t').size == lines[0].split('\t').size })
        val probe = SystemProbe(35, true, false, -1, -2).tsv()
        assertEquals("35\t1\t0\t-1\t-2", probe.lines()[1])
        assertTrue((lines.drop(1) + probe.lines().drop(1)).flatMap { it.split('\t') }.all { it.toLongOrNull() != null })
    }

    @Test fun traditionalChineseSharesZhPackAndSupportsReverseJapanese() = runBlocking {
        assertEquals(setOf(LanguagePack.Japanese, LanguagePack.Chinese), LiteTarget.TraditionalChinese.packs)
        assertTrue(LiteTarget.TraditionalChinese.isChinese)
        assertFalse(LiteTarget.English.isChinese)
        val backend = object : LiteBackend by Backend() {
            override suspend fun translateToJapanese(sourceCode: String, lines: List<String>): List<String> {
                assertEquals("zh", sourceCode)
                return lines.map { "ja:$it" }
            }
        }
        val result = MlKitEngine(backend).translateToJapanese("zh", listOf("可以刷卡嗎？", "", "可以刷卡嗎？"))
        assertEquals(listOf("ja:可以刷卡嗎？", "", "ja:可以刷卡嗎？"), result.lines)
    }
}
