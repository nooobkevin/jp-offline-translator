package io.github.nooobkevin.jpoffline

internal enum class LiveHeat { Normal, Hot, Critical }

internal data class LiveCounts(val analyzed: Long, val skipped: Long, val workMs: Long, val windowMs: Long)

internal class LiveThrottle {
    private var runningAt: Long? = null
    private var windowStart: Long? = null
    private var lastStart: Long? = null
    private var analyzed = 0L
    private var skipped = 0L
    private var workMs = 0L
    private var windowMs = 0L

    fun offer(
        at: Long,
        intervalMs: Long,
        heat: LiveHeat,
        still: Boolean,
        allowed: Boolean = true,
        powerSave: Boolean = false,
    ): Boolean {
        if (windowStart == null) windowStart = at
        val backoff = when {
            powerSave -> 2_500L
            heat == LiveHeat.Hot -> 2_000L
            still -> 1_200L
            else -> 0L
        }
        val interval = maxOf(intervalMs, backoff)
        if (!allowed || runningAt != null || heat == LiveHeat.Critical ||
            lastStart?.let { at - it < interval } == true) {
            skipped++
            return false
        }
        analyzed++
        lastStart = at
        runningAt = at
        return true
    }

    fun finish(at: Long) {
        runningAt?.let { workMs += at - it }
        runningAt = null
    }

    fun pause(at: Long) {
        finish(at)
        windowStart?.let { windowMs += at - it }
        windowStart = null
        lastStart = null
    }

    fun counts(at: Long) = LiveCounts(analyzed, skipped, workMs + (runningAt?.let { at - it } ?: 0L),
        windowMs + (windowStart?.let { at - it } ?: 0L))
}

internal data class LiveParagraph(val source: String, val box: ImageRect) {
    val key = liveWhitespace.replace(source.trim(), " ")
}

private val liveWhitespace = Regex("""\s+""")

internal fun intersectionOverUnion(first: ImageRect, second: ImageRect): Float {
    val overlap = first.intersect(second) ?: return 0f
    fun ImageRect.area() = size.width * size.height
    return overlap.area() / (first.area() + second.area() - overlap.area())
}

internal class LiveTracker {
    private var previous: List<LiveParagraph>? = null
    private var committed = emptyList<LiveParagraph>()
    private var sightings = 0
    private var steady = 0
    val still get() = steady >= 2

    private fun matches(first: List<LiveParagraph>, second: List<LiveParagraph>, overlap: Float) =
        first.size == second.size && first.indices.all { index ->
            first[index].key == second[index].key && intersectionOverUnion(first[index].box, second[index].box) >= overlap
        }

    fun observe(frame: List<LiveParagraph>): List<LiveParagraph> {
        val prior = previous
        sightings = if (prior != null && matches(prior, frame, .5f)) 2 else 1
        steady = if (prior != null && matches(prior, frame, .85f)) minOf(2, steady + 1) else 0
        previous = frame
        committed = when {
            matches(committed, frame, .5f) -> committed.zip(frame) { old, next ->
                val oldBox = old.box
                val newBox = next.box
                fun blend(before: Float, after: Float) = before + (after - before) * .4f
                next.copy(box = ImageRect(blend(oldBox.left, newBox.left), blend(oldBox.top, newBox.top),
                    blend(oldBox.right, newBox.right), blend(oldBox.bottom, newBox.bottom)))
            }
            sightings == 2 -> frame
            else -> committed
        }
        return committed
    }

    fun reset() {
        previous = null
        committed = emptyList()
        sightings = 0
        steady = 0
    }
}

internal class LiveTranslationCache(private val capacity: Int = 128) {
    private val values = LinkedHashMap<Pair<LiteTarget, String>, String>(capacity, .75f, true)

    suspend fun translate(
        target: LiteTarget,
        paragraphs: List<LiveParagraph>,
        infer: suspend (List<String>) -> List<String>,
    ): Pair<List<String>, Int> {
        val resolved = mutableMapOf<String, String>()
        paragraphs.forEach { values[target to it.key]?.let { text -> resolved[it.key] = text } }
        val missing = paragraphs.distinctBy(LiveParagraph::key).filterNot { it.key in resolved }
        if (missing.isNotEmpty()) {
            val translated = infer(missing.map(LiveParagraph::source))
            check(translated.size == missing.size)
            missing.zip(translated).forEach { (paragraph, text) ->
                values[target to paragraph.key] = text
                resolved[paragraph.key] = text
            }
            while (values.size > capacity) values.remove(values.keys.first())
        }
        return paragraphs.map { resolved.getValue(it.key) } to missing.size
    }
}

internal fun cameraOrientation(rotation: Int) = when (rotation) {
    90 -> ExifOrientation.Rotate90
    180 -> ExifOrientation.Rotate180
    270 -> ExifOrientation.Rotate270
    else -> ExifOrientation.Normal
}

internal fun projectLiveBox(
    normalized: ImageRect,
    buffer: ImageSize,
    rotation: Int,
    viewport: ImageSize,
    bufferToView: (ImagePoint) -> ImagePoint,
): ImageRect? {
    val upright = cameraOrientation(rotation).uprightSize(buffer)
    val inverse = cameraOrientation((360 - rotation) % 360)
    return normalized.quad().map { point ->
        bufferToView(inverse.apply(ImagePoint(point.x * upright.width, point.y * upright.height), upright))
    }.bounds.intersect(ImageRect(0f, 0f, viewport.width, viewport.height))
}

internal data class LiveReport(
    val counts: LiveCounts,
    val ocrMs: Long = -1,
    val groupingMs: Long = -1,
    val translationMs: Long = -1,
    val latencyMs: Long = -1,
    val translatedUnits: Int = -1,
    val thermal: Int = -1,
) {
    fun tsv(): String {
        val duty = if (counts.windowMs > 0) counts.workMs * 1_000 / counts.windowMs else -1
        return "frames_analyzed\tframes_skipped\twork_ms\twindow_ms\tduty_permille\tlast_ocr_ms\tlast_grouping_ms" +
            "\tlast_translation_ms\tlast_live_ms\tlast_translated_units\tthermal\n" +
            listOf(counts.analyzed, counts.skipped, counts.workMs, counts.windowMs, duty, ocrMs,
                groupingMs, translationMs, latencyMs, translatedUnits, thermal).joinToString("\t")
    }
}
