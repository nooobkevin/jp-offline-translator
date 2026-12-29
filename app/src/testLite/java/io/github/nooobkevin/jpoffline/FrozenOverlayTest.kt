package io.github.nooobkevin.jpoffline

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FrozenOverlayTest {
    @Test fun frozenLayoutUsesQuarterZoomBucketsWithoutUndersizingText() {
        assertEquals(1f, frozenLayoutZoom(1f), .001f)
        assertEquals(1f, frozenLayoutZoom(1.24f), .001f)
        assertEquals(1.25f, frozenLayoutZoom(1.25f), .001f)
        assertEquals(1.25f, frozenLayoutZoom(1.49f), .001f)
        assertEquals(8f, frozenLayoutZoom(8f), .001f)
        for (step in 100..800) {
            val zoom = step / 100f
            assertTrue(frozenLayoutZoom(zoom) <= zoom)
        }
    }

    @Test fun tinyBoxExpandsAndEllipsizesAtFontFloorWithoutCoveringOtherRows() {
        val frame = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val quad = ImageRect(20f, 35f, 50f, 43f).quad()
        val label = checkNotNull(prepareFrozenOverlay(frame, 0, quad, "Library entrance on the right"))
        val rows = FrozenRows(frame.imageSize, listOf(label.label.box), listOf(label))
        val fit = rows.layout(11f).single()
        assertEquals(11f, fit.ink.textSize, .01f)
        assertTrue(fit.label.box.bounds.size.height > 8f)
        assertTrue(checkNotNull(fit.paragraph).getEllipsisCount(0) > 0)
        assertEquals("Library entrance on the right", fit.label.text)
        assertTrue(rows.copy(occupied = rows.occupied + OverlayLineBox(1, ImageRect(20f, 29f, 50f, 35f)))
            .layout(11f).isEmpty())
        frame.recycle()
        assertNull(prepareFrozenOverlay(frame, 0, quad, "Library"))
        assertNull(prepareFrozenRows(OcrImage(frame, emptyList()), emptyList()))
    }

    @Test fun tiltedFillBlendsEdgePixels() {
        val source = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val destination = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val quad = ImageQuad(ImagePoint(12f, 11f), ImagePoint(84f, 37f), ImagePoint(75f, 61f), ImagePoint(3f, 35f))
        val frozen = checkNotNull(prepareFrozenOverlay(source, 0, quad, "入口"))
        val overlay = FrozenRows(source.imageSize, emptyList(), listOf(frozen)).layout(11f).single()
        Canvas(destination).drawPreparedOverlay(overlay, Paint())
        val edgeColors = (12..30).flatMap { x -> (10..20).map { y -> Color.red(destination.getPixel(x, y)) } }
        assertTrue(edgeColors.any { it in 1..254 })
        assertTrue(edgeColors.containsAll(listOf(0, 255)))
    }
}
