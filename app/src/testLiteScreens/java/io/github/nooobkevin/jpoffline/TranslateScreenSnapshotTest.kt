package io.github.nooobkevin.jpoffline

import android.graphics.BitmapFactory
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
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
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

    private fun paragraphs() = groupParagraphs(sourceRows.map { (rect, text, block) ->
        OcrLine(text, rect.left.toInt(), rect.top.toInt(), rect.bottom.toInt(), rect.quad(), block)
    }).map(OcrParagraph::line)

    @Test fun liveCameraPlaceholder() {
        val frame = bitmap
        val source = frame.asImageBitmap()
        val groups = paragraphs()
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
        val image = OcrImage(bitmap, paragraphs())
        check(image.lines.size == translated.size && image.lines[1].sourceRows == 2)
        val labels = overlayBackgrounds(image).map { (box, color) ->
            prepareParagraphOverlay(OverlayLabel(box, translated[box.index], color))
        }
        val photo = LitePhoto(image, LiteTarget.Chinese, translated, labels, 1)
        compose.setContent {
            LiteTheme {
                LensScreen("✦ Detect language", "Chinese", result = true, translated = true, history = true,
                    status = "SIMULATED TRANSLATION") { modifier ->
                    FrozenPhoto(photo, modifier)
                }
            }
        }
        compose.onNodeWithText("Copy").assertIsEnabled()
        compose.onNodeWithText("Share").assertIsEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("paragraph-result-host.png").absolutePath)
    }
}
