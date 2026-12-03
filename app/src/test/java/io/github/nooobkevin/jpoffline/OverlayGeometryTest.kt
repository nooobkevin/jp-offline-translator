package io.github.nooobkevin.jpoffline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OverlayGeometryTest {
    @Test
    fun mapsExifRotationsAndUprightDimensions() {
        val source = ImageSize(400f, 200f)
        val point = ImagePoint(30f, 50f)
        val expected = mapOf(
            1 to ImagePoint(30f, 50f),
            6 to ImagePoint(150f, 30f),
            3 to ImagePoint(370f, 150f),
            8 to ImagePoint(50f, 370f),
        )
        for ((tag, upright) in expected) {
            val orientation = ExifOrientation.fromTag(tag)
            assertEquals(upright, orientation.apply(point, source))
            assertEquals(
                if (tag == 6 || tag == 8) ImageSize(200f, 400f) else source,
                orientation.uprightSize(source),
            )
        }
    }

    @Test
    fun mapsMirroredExifTagsAndDefaultsToNormal() {
        val source = ImageSize(400f, 200f)
        val point = ImagePoint(30f, 50f)
        assertEquals(ExifOrientation.Normal, ExifOrientation.fromTag(0))
        assertEquals(ImagePoint(370f, 50f), ExifOrientation.fromTag(2).apply(point, source))
        assertEquals(ImagePoint(30f, 150f), ExifOrientation.fromTag(4).apply(point, source))
        assertEquals(ImagePoint(50f, 30f), ExifOrientation.fromTag(5).apply(point, source))
        assertEquals(ImagePoint(150f, 370f), ExifOrientation.fromTag(7).apply(point, source))
    }

    @Test
    fun mapsDownsampledUprightOcrCoordinatesWithLetterboxing() {
        val sample = imageSampleSize(4000, 2000, 1200)
        assertEquals(4, sample)
        val decoded = ImageSize(4000f / sample, 2000f / sample)
        val orientation = ExifOrientation.Rotate90
        val rectInOcrPixels = ImageRect(300f, 150f, 340f, 350f)
        val fit = fitImage(orientation.uprightSize(decoded), ImageSize(600f, 500f))
        assertEquals(ImageRect(175f, 0f, 425f, 500f), fit.bounds)
        assertEquals(0.5f, fit.scale, 0f)
        assertEquals(ImagePoint(325f, 75f), fit.map(rectInOcrPixels.quad().topLeft))
        assertEquals(ImagePoint(345f, 175f), fit.map(rectInOcrPixels.quad().bottomRight))
        assertEquals(ImagePoint(300f, 150f), orientation.apply(ImagePoint(150f, 200f), decoded))
        assertEquals(1, imageSampleSize(300, 600, 1200))
        assertEquals(2, imageSampleSize(1201, 200, 1200))
    }

    @Test
    fun centersVerticalLetterboxingAndScalesImageAndCornersTogetherWhenZoomed() {
        val decoded = ImageSize(300f, 100f)
        val viewport = ImageSize(600f, 500f)
        val base = fitImage(decoded, viewport)
        assertEquals(ImageRect(0f, 150f, 600f, 350f), base.bounds)
        assertEquals(ImagePoint(300f, 250f), base.map(ImagePoint(150f, 50f)))
        assertEquals(ImagePoint(0f, 0f), base.panLimits(viewport))
        val zoom = fitImage(decoded, viewport, 2f)
        assertEquals(ImageRect(-300f, 50f, 900f, 450f), zoom.bounds)
        assertEquals(ImagePoint(300f, 250f), zoom.map(ImagePoint(150f, 50f)))
        assertEquals(ImagePoint(-260f, 130f), zoom.map(ImagePoint(10f, 20f)))
        assertEquals(ImagePoint(300f, 0f), zoom.panLimits(viewport))
    }

    @Test
    fun mapsRotatedCornerPointsWithoutUsingAxisAlignedBounds() {
        val corners = listOf(
            ImagePoint(25f, 10f), ImagePoint(65f, 40f), ImagePoint(50f, 60f), ImagePoint(10f, 30f),
        )
        val box = ImageRect(10f, 10f, 65f, 60f)
        val quad = checkNotNull(overlayRegion(box, corners))
        val fittedQuad = quad.map(fitImage(ImageSize(100f, 100f), ImageSize(220f, 200f))::map)
        assertEquals(ImageSize(50f, 25f), quad.layoutSize)
        assertEquals(
            listOf(ImagePoint(60f, 20f), ImagePoint(140f, 80f), ImagePoint(110f, 120f), ImagePoint(30f, 60f)),
            fittedQuad.points,
        )
        assertEquals(box.quad(), overlayRegion(box, corners.reversed()))
        assertEquals(box.quad(), overlayRegion(box, emptyList()))
        assertNull(overlayRegion(null, corners.take(3)))
    }

    @Test
    fun binarySearchUsesLargestSizeThatFitsEveryLine() {
        assertEquals(
            OverlayTextFit(17),
            fitOverlayText(12, 40, 35) { size -> intArrayOf(size, size * 2) },
        )
    }

    @Test
    fun atFontFloorEllipsizesLastVisibleLineOrLeavesImageIntact() {
        val threeLines: (Int) -> IntArray = { intArrayOf(it + 2, it * 2 + 2, it * 3 + 2) }
        assertEquals(OverlayTextFit(12, maxLines = 2), fitOverlayText(12, 40, 26, threeLines))
        assertNull(fitOverlayText(12, 40, 13, threeLines))
    }
}
