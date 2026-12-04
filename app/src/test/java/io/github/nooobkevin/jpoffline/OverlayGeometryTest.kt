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
    fun lineFontComesFromImageBoxHeightAndScalesWithZoom() {
        val bounds = ImageRect(6f, 4f, 106f, 14f)
        val image = ImageSize(200f, 100f)
        val viewport = ImageSize(100f, 100f)
        val font = lineFontSize(bounds, 1.2f)
        val fit = fitImage(image, viewport)
        val zoomed = fitImage(image, viewport, 4f)
        assertEquals(7f, font, 0.001f)
        assertEquals(3.5f, font * fit.scale, 0.001f)
        assertEquals(14f, font * zoomed.scale, 0.001f)
    }

    @Test
    fun tinyLabelsCondenseInsteadOfUsingAFloorOrEllipsis() {
        val box = ImageRect(20f, 1f, 25f, 3f)
        assertEquals(1.68f, lineFontSize(box, 1f), 0.001f)
        assertEquals(0.24f, lineWidthScale(box, 20f), 0.001f)
        assertEquals(1f, lineWidthScale(box, 2f), 0f)
    }

    @Test
    fun clipsBoundsAndSplitsOverlapBetweenAdjacentLinesAndColumns() {
        val regions = listOf(
            ImageRect(-10f, 4f, 70f, 20f), ImageRect(60f, 4f, 120f, 20f),
            ImageRect(0f, 16f, 70f, 30f), ImageRect(110f, 0f, 150f, 30f),
        ).map(ImageRect::quad)
        val boxes = layoutLineBoxes(regions, ImageSize(100f, 30f))
        assertEquals(listOf(0, 1, 2), boxes.map { it.index })
        assertEquals(0f, boxes.first().bounds.left, 0f)
        assertEquals(100f, boxes[1].bounds.right, 0f)
        for (first in boxes.indices) for (second in first + 1 until boxes.size) {
            assertNull(boxes[first].bounds.intersect(boxes[second].bounds))
        }
    }

    @Test
    fun hitsThePaintedLineAfterZoomAndPanButNotOutsideIt() {
        val boxes = layoutLineBoxes(listOf(null, ImageRect(10f, 12f, 60f, 20f).quad()), ImageSize(100f, 60f))
        val fit = fitImage(ImageSize(100f, 60f), ImageSize(150f, 200f), 3f)
        val pan = ImagePoint(25f, -7f)
        fun tap(x: Float, y: Float) = fit.map(ImagePoint(x, y)).let { ImagePoint(it.x + pan.x, it.y + pan.y) }
        assertEquals(1, hitOverlayLine(boxes, fit, pan, tap(40f, 16f)))
        assertNull(hitOverlayLine(boxes, fit, pan, tap(40f, 23f)))
        assertNull(hitOverlayLine(boxes, fit, pan, tap(101f, 16f)))
    }

    @Test
    fun samplesBorderWithoutUsingCoveredInkAndPicksContrastingText() {
        val paper = 0xffece0ba.toInt()
        val black = 0xff000000.toInt()
        val box = ImageRect(0f, 4f, 14f, 12f)
        val result = sampleLineBackground(box, 16, 16) { column, row ->
            if (box.contains(ImagePoint(column.toFloat(), row.toFloat())) || column == 2) black else paper
        }
        assertEquals(paper, result)
        assertEquals(black, contrastInk(result))
        assertEquals(0xffffffff.toInt(), contrastInk(0xff263048.toInt()))
    }

    @Test
    fun activeSelectionTracksTranslatedOverlayAndClearsOnOriginalView() {
        val boxes = listOf(OverlayLineBox(2, ImageRect(10f, 10f, 90f, 30f)))
        assertEquals(boxes.single(), activeOverlaySelection(2, translated = true, boxes))
        assertNull(activeOverlaySelection(2, translated = false, boxes))
        assertNull(activeOverlaySelection(1, translated = true, boxes))
        assertNull(activeOverlaySelection(null, translated = true, boxes))
    }
}
