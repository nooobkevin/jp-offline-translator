package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteInferenceSmokeTest {
    @Test fun syntheticPhoto() = runBlocking {
        val target = LiteTarget.Chinese
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val provision = InstrumentationRegistry.getArguments().getString("download_packs") == "true"
        val bitmap = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.WHITE) }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 68f }
        listOf("星見図書館", "本日は午後六時まで", "開館しています。", "入館料：￥1,280").forEachIndexed { index, text ->
            canvas.drawText(text, 220f, 160f + index * 110f, ink)
        }
        val backend = MlKitBackend()
        val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        val engine = MlKitEngine(backend)
        fun report(vararg fields: Pair<String, Long>) {
            instrumentation.sendStatus(0, Bundle().apply {
                fields.forEach { (key, value) -> putString(key, value.toString()) }
            })
        }
        try {
            var ready = false
            var packCode = -3
            val packStart = SystemClock.elapsedRealtime()
            try {
                val checked = withTimeoutOrNull(120_000L) {
                    if (provision) {
                        val installed = backend.downloaded()
                        for (pack in target.packs - installed) backend.download(pack)
                    }
                    engine.prepare(target).containsAll(target.packs)
                }
                ready = checked == true
                packCode = if (checked == null) -2 else if (ready) 0 else -3
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                packCode = mlKitErrorCode(error)
            } finally {
                report("pack_requested" to if (provision) 1L else 0L, "pack_ready" to if (ready) 1L else 0L,
                    "pack_code" to packCode.toLong(), "pack_ms" to SystemClock.elapsedRealtime() - packStart)
            }
            for (trial in 0..2) {
                val start = SystemClock.elapsedRealtime()
                val lines = withTimeout(120_000L) { recognizeJapanese(bitmap, recognizer, wholeBlocks = false) }
                val ocrDone = SystemClock.elapsedRealtime()
                val paragraphs = groupParagraphs(lines).map(OcrParagraph::line)
                val grouped = SystemClock.elapsedRealtime()
                report("trial" to trial.toLong(), "line_count" to lines.size.toLong(),
                    "paragraph_count" to paragraphs.size.toLong(), "ocr_ms" to ocrDone - start,
                    "grouping_ms" to grouped - ocrDone)
                assertTrue("Synthetic Japanese OCR returned no lines", paragraphs.isNotEmpty())
                if (!ready) continue
                val translation = withTimeoutOrNull(120_000L) {
                    try {
                        engine.translateInstalled(LiteInput(target, paragraphs.map(OcrLine::text)))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        report("translation_error" to mlKitErrorCode(error).toLong())
                        null
                    }
                }
                if (translation == null) {
                    report("trial" to trial.toLong(), "translation_ok" to 0L)
                    continue
                }
                val translated = SystemClock.elapsedRealtime()
                val resultCanvas = Canvas(Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888))
                val prepared = overlayBackgrounds(OcrImage(bitmap, paragraphs)).map { (box, color) ->
                    prepareParagraphOverlay(OverlayLabel(box, translation.lines[box.index], color))
                }
                prepared.forEach { resultCanvas.drawPreparedOverlay(it, ink) }
                val done = SystemClock.elapsedRealtime()
                report("trial" to trial.toLong(), "translation_ok" to 1L, "translation_ms" to translated - grouped,
                    "draw_ms" to done - translated, "pipeline_ms" to done - start)
            }
        } finally {
            recognizer.close()
            backend.close()
        }
    }
}
