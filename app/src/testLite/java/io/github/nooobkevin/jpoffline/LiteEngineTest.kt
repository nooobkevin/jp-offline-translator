package io.github.nooobkevin.jpoffline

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
        override fun downloaded() = installed.toSet()
        override fun download(pack: LanguagePack) {
            downloads += pack
            check(!fail)
            installed += pack
        }
        override fun translate(target: LiteTarget, lines: List<String>): List<String> {
            translated = lines
            return lines.map { "translated:$it" }
        }
    }

    @Test fun firstSupportingEngineWins() {
        val mlKit = MlKitEngine(Backend())
        val notSupported = object : LiteEngine by mlKit {
            override fun supports(setup: LiteTarget) = false
        }
        assertSame(mlKit, selectTranslationEngine(listOf(notSupported, mlKit), LiteTarget.Chinese))
        assertNull(selectTranslationEngine(listOf(notSupported), LiteTarget.English))
    }

    @Test fun onlyExplicitDownloadTransitionsFromMissingToReady() {
        val backend = Backend()
        val statuses = mutableListOf(packStatus(backend.downloaded(), LanguagePack.Chinese))
        downloadPack(LanguagePack.Chinese, backend, { -1 }, { statuses += it })
        assertEquals(listOf(PackStage.Missing, PackStage.Downloading, PackStage.Ready), statuses.map { it.stage })
        assertEquals(listOf(LanguagePack.Chinese), backend.downloads)
    }

    @Test fun downloadFailureIsRetryableAndReportsOnlyAnErrorCode() {
        val backend = Backend().apply { fail = true }
        val statuses = mutableListOf<PackStatus>()
        downloadPack(LanguagePack.Chinese, backend, { 17 }, { statuses += it })
        assertEquals(listOf(PackStatus(PackStage.Downloading), PackStatus(PackStage.Failed, 17)), statuses)
        assertFalse(LanguagePack.Chinese in backend.downloaded())
        backend.fail = false
        downloadPack(LanguagePack.Chinese, backend, { 17 }, { statuses += it })
        assertEquals(PackStatus(PackStage.Ready), statuses.last())
    }

    @Test fun translationRefusesMissingPacksWithoutDownloading() {
        val backend = Backend().apply { installed += LanguagePack.Japanese }
        val engine = MlKitEngine(backend)
        assertEquals(setOf(LanguagePack.Japanese), engine.prepare(LiteTarget.Chinese))
        assertThrows(IllegalStateException::class.java) {
            engine.translate(LiteInput(LiteTarget.Chinese, listOf("架空")))
        }
        assertEquals(emptyList<LanguagePack>(), backend.downloads)
        assertEquals(emptyList<String>(), backend.translated)
    }

    @Test fun translationKeepsBlockOrderAndDeduplicatesCallsWithoutDownloading() {
        val backend = Backend().apply { installed += LanguagePack.Japanese }
        val result = MlKitEngine(backend).translate(LiteInput(LiteTarget.English, listOf("最初", "", "次", "最初")))
        assertEquals(listOf("最初", "次"), backend.translated)
        assertEquals(listOf("translated:最初", "", "translated:次", "translated:最初"), result.lines)
        assertEquals(emptyList<LanguagePack>(), backend.downloads)
    }

    @Test fun benchmarkAndProbeTsvOnlyHaveNumericData() {
        val rows = listOf(
            LiteBenchmarkRow(1, 1, true, 0, 3, 10, 25, 37, true),
            LiteBenchmarkRow(1, 2, false, 1, 0, 0, -1, 4, false),
        )
        val lines = rows.liteTsv().lines()
        assertTrue(lines.first().startsWith("engine\t"))
        assertEquals("1\t1\t1\t0\t3\t10\t25\t37\t1", lines[1])
        assertEquals("1\t2\t0\t1\t0\t0\t-1\t4\t0", lines[2])
        val probe = SystemProbe(35, true, false, -1, -2).tsv()
        assertEquals("35\t1\t0\t-1\t-2", probe.lines()[1])
        assertTrue((lines.drop(1) + probe.lines().drop(1)).flatMap { it.split('\t') }.all { it.toLongOrNull() != null })
    }
}
