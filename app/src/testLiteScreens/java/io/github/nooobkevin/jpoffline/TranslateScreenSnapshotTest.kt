package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import kotlin.system.measureNanoTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h850dp-xhdpi")
class TranslateScreenSnapshotTest {
    @get:Rule val compose = createComposeRule()

    private val dir get() = File(checkNotNull(System.getProperty("lite.screen.dir")))
    private val bitmap get() = checkNotNull(BitmapFactory.decodeFile(dir.resolve("synthetic-japanese.jpg").absolutePath))
    private val sourceRows = listOf(
        Triple(ImageRect(350f, 165f, 825f, 275f), "星見図書館", 0),
        Triple(ImageRect(300f, 329f, 902f, 405f), "本日は午後六時まで", 1),
        Triple(ImageRect(300f, 416f, 880f, 493f), "開館しています。", 1),
        Triple(ImageRect(300f, 563f, 835f, 640f), "入館料：￥1,280", 2),
        Triple(ImageRect(300f, 664f, 838f, 744f), "入口は右側です。", 3),
    )
    private val translated = listOf("星见图书馆", "今天开放至下午六点。", "入场费：￥1,280", "入口在右侧。")

    private fun lines() = sourceRows.map { (rect, text, block) ->
        OcrLine(text, rect.left.toInt(), rect.top.toInt(), rect.bottom.toInt(), rect.quad(), block)
    }

    @Test fun liveCameraPlaceholder() {
        val frame = bitmap
        val source = frame.asImageBitmap()
        val groups = groupParagraphs(lines()).map(OcrParagraph::line)
        compose.setContent {
            LiteTheme {
                LensScreen("✦ Detect language", "Chinese", result = false, shutterEnabled = true, flash = true,
                    liveEnabled = true, liveShowing = true, onLiveToggle = {}) { modifier ->
                    var viewport by remember { mutableStateOf(ImageSize(0f, 0f)) }
                    Box(modifier.background(Color(0xff202725)).onSizeChanged {
                        viewport = ImageSize(it.width.toFloat(), it.height.toFloat())
                    }) {
                        Image(source, "Synthetic camera frame", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        if (viewport.width > 0) {
                            val labels = remember(viewport) {
                                val fit = fitImage(frame.imageSize, viewport)
                                groups.mapIndexed { index, line ->
                                    val bounds = checkNotNull(line.region).map(fit::map).bounds
                                    prepareParagraphOverlay(OverlayLabel(OverlayLineBox(index, bounds),
                                        translated[index], 0xff202124.toInt()))
                                }
                            }
                            LiveOverlay(LiveLayer(viewport, labels), Modifier.fillMaxSize())
                        }
                        Text("CAMERA PLACEHOLDER", Modifier.align(Alignment.Center).padding(bottom = 308.dp),
                            color = Color.White)
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("Capture and translate").assertIsEnabled()
        compose.onNodeWithText("Search").assertIsNotEnabled()
        compose.onNodeWithText("Live: on").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("live-overlay-host.png").absolutePath)
    }

    @Test fun translatedOverlay() {
        val image = OcrImage(bitmap, lines())
        val paragraphs = groupParagraphs(image.lines)
        check(paragraphs.size == translated.size && paragraphs[1].rows.size == 2)
        val labels = prepareFrozenRows(image, mapParagraphRows(image.lines, paragraphs, translated))
        assertEquals(listOf(0, 1, 2, 3, 4), labels.map { it.label.box.index })
        val photo = LitePhoto(image, LiteTarget.Chinese, translated, labels, 1, paragraphs)
        compose.setContent {
            LiteTheme {
                var original by remember { mutableStateOf(false) }
                LensScreen("✦ Detect language", "Chinese", result = true, translated = true, history = true,
                    status = "SIMULATED TRANSLATION", showingOriginal = original,
                    onToggleOriginal = { original = !original }) { modifier ->
                    FrozenPhoto(photo, modifier, showTranslation = !original)
                }
            }
        }
        compose.onNodeWithText("Copy").assertIsEnabled()
        compose.onNodeWithText("Share").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("paragraph-result-host.png").absolutePath)
        compose.onNodeWithText("Original").performClick()
        compose.onNodeWithContentDescription("Original image").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("frozen-original-host.png").absolutePath)
        compose.onNodeWithText("Translation").performClick()
        compose.onNodeWithContentDescription("Image with translation overlay").assertIsEnabled()
    }

    @Test fun rotatedFrozenOverlayAndHostStageTimings() {
        val source = bitmap
        val frame = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val center = ImagePoint(frame.width / 2f, frame.height / 2f)
        val angle = 12f
        val radians = Math.toRadians(angle.toDouble())
        Canvas(frame).apply {
            drawColor(0xff17191a.toInt())
            rotate(angle, center.x, center.y)
            drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val originalRows = lines()
        val rotatedRows = originalRows.map { line ->
            line.copy(region = line.region?.map { point ->
                val dx = point.x - center.x
                val dy = point.y - center.y
                ImagePoint((center.x + dx * cos(radians) - dy * sin(radians)).toFloat(),
                    (center.y + dx * sin(radians) + dy * cos(radians)).toFloat())
            })
        }
        val image = OcrImage(frame, rotatedRows)
        val paragraphs = groupParagraphs(originalRows)
        val rows = mapParagraphRows(rotatedRows, paragraphs, translated)
        val labels = prepareFrozenRows(image, rows)

        val drawing = Canvas(Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888))
        val paint = Paint()
        fun report(name: String, work: () -> Unit) {
            repeat(40) { work() }
            val times = List(101) { measureNanoTime(work) }.sorted()
            println("frozen_host_${name}_p50_us=${times[50] / 1_000} p95_us=${times[95] / 1_000}")
        }
        report("grouping") { groupParagraphs(originalRows) }
        report("row_mapping") { mapParagraphRows(rotatedRows, paragraphs, translated) }
        report("overlay_prep") { prepareFrozenRows(image, rows) }
        report("overlay_draw") { labels.forEach { drawing.drawPreparedOverlay(it, paint) } }

        val placement = checkNotNull(labels.first().placement)
        val edge = floatArrayOf(0f, 0f, placement.size.width, 0f)
        placement.transform.mapPoints(edge)
        assertTrue(edge[2] > edge[0] && edge[3] > edge[1])
        val tall = ImageRect(300f, 300f, 332f, 520f).quad()
        val vertical = checkNotNull(prepareFrozenOverlay(frame, 0, tall, "入口在右侧。"))
        val verticalPlacement = checkNotNull(vertical.placement)
        val verticalEdge = floatArrayOf(0f, 0f, verticalPlacement.size.width, 0f)
        verticalPlacement.transform.mapPoints(verticalEdge)
        assertEquals(220f, verticalEdge[3] - verticalEdge[1], .1f)
        assertEquals(32f, verticalPlacement.size.height, .1f)
        val photo = LitePhoto(image, LiteTarget.Chinese, translated, labels, 1, paragraphs)
        compose.setContent {
            LiteTheme {
                LensScreen("✦ Detect language", "Chinese", result = true, translated = true,
                    status = "SIMULATED TRANSLATION · ROTATED SYNTHETIC SIGN") { modifier ->
                    FrozenPhoto(photo, modifier)
                }
            }
        }
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("frozen-rotated-host.png").absolutePath)
    }
}
