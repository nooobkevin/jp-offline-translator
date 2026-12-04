package io.github.nooobkevin.jpoffline

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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

    @Test fun liveCameraPlaceholder() {
        val source = bitmap.asImageBitmap()
        compose.setContent {
            LiteTheme {
                LensScreen("✦ Detect language", "Chinese", result = false, shutterEnabled = true, flash = true) { modifier ->
                    Box(modifier.background(Color(0xff202725))) {
                        Image(source, "Synthetic camera frame", Modifier.align(Alignment.Center), contentScale = ContentScale.Fit)
                        Text("CAMERA PLACEHOLDER", Modifier.align(Alignment.Center).padding(bottom = 308.dp),
                            color = Color.White)
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("Capture and translate").assertIsEnabled()
        compose.onNodeWithText("Search").assertIsNotEnabled()
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("live-camera-host.png").absolutePath)
    }

    @Test fun translatedOverlay() {
        val bounds = listOf(
            ImageRect(352f, 150f, 848f, 273f),
            ImageRect(279f, 363f, 922f, 437f),
            ImageRect(335f, 522f, 865f, 590f),
            ImageRect(282f, 668f, 920f, 741f),
        )
        val japanese = listOf("星見図書館", "本日は開館しています", "入口は右側です", "静かにお入りください")
        val chinese = listOf("观星图书馆", "今天正常开放", "入口在右侧", "请安静入内")
        val image = OcrImage(bitmap, bounds.mapIndexed { index, rect ->
            OcrLine(japanese[index], rect.left.toInt(), rect.top.toInt(), rect.bottom.toInt(), rect.quad(), index)
        })
        val labels = overlayBackgrounds(image).map { (box, color) ->
            prepareOverlay(OverlayLabel(box, chinese[box.index], color))
        }
        val photo = LitePhoto(image, LiteTarget.Chinese, chinese, labels, 1)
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
        compose.onNodeWithTag("translate-screen").captureRoboImage(dir.resolve("overlay-result-host.png").absolutePath)
    }
}
