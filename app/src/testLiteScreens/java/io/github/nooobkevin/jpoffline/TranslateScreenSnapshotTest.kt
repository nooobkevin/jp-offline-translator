package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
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
                LensScreen("Chinese", result = false, shutterEnabled = true,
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
        compose.onNodeWithText("Search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Source language").assertDoesNotExist()
        compose.onNodeWithContentDescription("Turn flash on").assertDoesNotExist()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("下載離線語言包").assertIsEnabled()
        compose.onNodeWithText("Last translation").assertDoesNotExist()
        compose.onNodeWithText("Translation help").assertIsEnabled()
        compose.onNodeWithText("下載離線語言包").performClick()
        compose.onNodeWithText("Live: on").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("live-overlay-host.png").absolutePath)
    }

    @Test fun translatedOverlay() {
        val image = OcrImage(bitmap, lines())
        val paragraphs = groupParagraphs(image.lines)
        check(paragraphs.size == translated.size && paragraphs[1].rows.size == 2)
        val labels = checkNotNull(prepareFrozenRows(image, mapParagraphRows(image.lines, paragraphs, translated)))
        assertEquals(listOf(0, 1, 2, 3, 4), labels.overlays.map { it.label.box.index })
        val photo = LitePhoto(image, LiteTarget.Chinese, translated, labels, 1, paragraphs)
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            LiteTheme {
                var translated by rememberPhotoTranslation(photo.id)
                LensScreen("Chinese", result = true, translated = true,
                    status = "SIMULATED TRANSLATION", showingOriginal = !translated,
                    onToggleOriginal = { translated = !translated }) { modifier ->
                    FrozenPhoto(photo, modifier, showTranslation = translated)
                }
            }
        }
        compose.onNodeWithText("Copy").assertIsEnabled()
        compose.onNodeWithText("Share").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("paragraph-result-host.png").absolutePath)
        compose.onNodeWithText("Original").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithContentDescription("Original image").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("frozen-original-host.png").absolutePath)
        compose.onNodeWithText("Translation").performClick()
        compose.onNodeWithContentDescription("Image with translation overlay").assertIsEnabled()
    }

    @Test fun rotatedFrozenOverlay() {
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
        val labels = checkNotNull(prepareFrozenRows(image, rows))
        val placement = labels.overlays.first().placement
        val edge = floatArrayOf(0f, 0f, placement.size.width, 0f)
        placement.transform.mapPoints(edge)
        assertTrue(edge[2] > edge[0] && edge[3] > edge[1])
        val tall = ImageRect(300f, 300f, 332f, 520f).quad()
        val vertical = checkNotNull(prepareFrozenOverlay(frame, 0, tall, "入口在右侧。"))
        val verticalPlacement = vertical.placement
        val verticalEdge = floatArrayOf(0f, 0f, verticalPlacement.size.width, 0f)
        verticalPlacement.transform.mapPoints(verticalEdge)
        assertEquals(220f, verticalEdge[3] - verticalEdge[1], .1f)
        assertEquals(32f, verticalPlacement.size.height, .1f)
        val photo = LitePhoto(image, LiteTarget.Chinese, translated, labels, 1, paragraphs)
        compose.setContent {
            LiteTheme {
                LensScreen("Chinese", result = true, translated = true,
                    status = "SIMULATED TRANSLATION · ROTATED SYNTHETIC SIGN") { modifier ->
                    FrozenPhoto(photo, modifier)
                }
            }
        }
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("frozen-rotated-host.png").absolutePath)
    }

    @Test fun bilingualSheetLeavesEnglishPixelsAlone() {
        val frame = checkNotNull(BitmapFactory.decodeFile(dir.resolve("synthetic-bilingual.png").absolutePath))
        val lines = listOf(
            qualityRow("植物温室は今週末まで", 70, 234, 430, 50, 1),
            qualityRow("Weekend tour", 622, 234, 345, 50),
            qualityRow("公開しています。", 70, 296, 365, 50, 2),
            qualityRow("Meet by the fountain.", 622, 296, 455, 50),
            qualityRow("受付", 70, 445, 440, 52, 3),
            qualityRow("Guest Services", 622, 445, 335, 52, 3),
        )
        val groups = groupParagraphs(lines)
        val plan = planLiteSources(groups.map(OcrParagraph::source), chinese = true)
        assertEquals(listOf("植物温室は今週末まで公開しています。"), plan.requests)
        val output = plan.restore(listOf("植物温室开放至本周末。"))
        assertEquals(listOf("Weekend tour", "Meet by the fountain.", "Guest Services"), output.filter { it.rowScript() == RowScript.Latin })
        val image = OcrImage(frame, lines)
        val labels = checkNotNull(prepareFrozenRows(image, mapLiteRows(lines, groups, plan, output)))
        assertEquals(listOf(0, 2, 4), labels.overlays.map { it.label.box.index })
        val photo = LitePhoto(image, LiteTarget.Chinese, output, labels, 1, groups)
        compose.setContent {
            LiteTheme {
                LensScreen("Chinese", result = true, translated = true, status = "SIMULATED TRANSLATION · BILINGUAL SHEET") {
                    modifier -> FrozenPhoto(photo, modifier)
                }
            }
        }
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("bilingual-result-host.png").absolutePath)
    }

    @Test fun frozenZoomAndPanRestoreWithTheSamePhoto() {
        val frame = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        var viewport: ImageRect? = null
        var fontFloor = 0f
        var layouts = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            LiteTheme {
                val layout = remember {
                    { minimum: Float ->
                        layouts++
                        fontFloor = minimum
                        emptyList<PreparedOverlay>()
                    }
                }
                OverlayPreview(frame, emptyList(), true, null, { viewport = it },
                    Modifier.size(200.dp), layoutFrozen = layout) {}
            }
        }
        val fit = compose.runOnIdle { checkNotNull(viewport) }
        val photo = compose.onNodeWithContentDescription("Image with translation overlay")
        photo.captureRoboImage(dir.resolve("overlay-fit-host.png").absolutePath)
        val fitFontFloor = compose.runOnIdle { fontFloor }
        photo.performTouchInput {
            pinch(center - Offset(width * .12f, 0f), center - Offset(width * .42f, 0f),
                center + Offset(width * .12f, 0f), center + Offset(width * .42f, 0f))
        }
        val zoomed = compose.runOnIdle { checkNotNull(viewport) }
        assertTrue(zoomed.size.width < fit.size.width)
        photo.captureRoboImage(dir.resolve("overlay-zoom-host.png").absolutePath)
        val zoomFontFloor = compose.runOnIdle { fontFloor }
        assertTrue("Fit floor $fitFontFloor; zoomed floor $zoomFontFloor",
            zoomFontFloor > 0f && zoomFontFloor < fitFontFloor)
        val layoutsBeforePan = compose.runOnIdle { layouts }
        photo.performTouchInput { swipe(center, center + Offset(width * .19f, 0f)) }
        val panned = compose.runOnIdle { checkNotNull(viewport) }
        assertTrue(panned.left < zoomed.left)
        photo.captureRoboImage(dir.resolve("overlay-pan-host.png").absolutePath)
        assertEquals(layoutsBeforePan, compose.runOnIdle { layouts })
        restoration.emulateSavedInstanceStateRestore()
        val restored = compose.runOnIdle { checkNotNull(viewport) }
        assertEquals(panned.left, restored.left, .01f)
        assertEquals(panned.size.width, restored.size.width, .01f)
    }

    @Test fun translationHelpDisplaysAttributionLinkAndDisclaimer() {
        var link: String? = null
        compose.setContent {
            LiteTheme {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        link = uri
                        throw IllegalArgumentException("No browser")
                    }
                }) {
                    Column(Modifier.testTag("translation-help")) { TranslationHelp() }
                }
            }
        }
        compose.onNodeWithText("Google Translate powers automatic translation", substring = true).assertExists()
        compose.onNodeWithText("Google Cloud Translation").assertIsEnabled()
        compose.onNodeWithText("GOOGLE DISCLAIMS ALL WARRANTIES", substring = true).assertExists()
        compose.onNodeWithTag("translation-help").captureRoboImage(dir.resolve("translation-help-host.png").absolutePath)
        compose.onNodeWithText("Google Cloud Translation").performClick()
        assertEquals("https://cloud.google.com/translate", compose.runOnIdle { link })
    }
}
