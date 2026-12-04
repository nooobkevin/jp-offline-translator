package io.github.nooobkevin.jpoffline

import android.graphics.Paint
import android.graphics.text.LineBreaker
import android.text.StaticLayout
import android.text.TextPaint

internal fun prepareParagraphOverlay(label: OverlayLabel): PreparedOverlay {
    val width = (label.box.bounds.size.width * .92f).toInt().coerceAtLeast(1)
    val height = label.box.bounds.size.height
    val text = label.text.trim().replace(Regex("""\s+"""), " ")
    fun layout(fontSize: Float): StaticLayout {
        val ink = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = contrastInk(label.background)
            textSize = fontSize
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, ink, width)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE).setIncludePad(false).build()
    }
    var lower = 1f
    var upper = (height * .78f).coerceAtLeast(lower)
    var fit = layout(lower)
    repeat(7) {
        val size = (lower + upper) / 2f
        val candidate = layout(size)
        if (candidate.height <= height * .92f) {
            lower = size
            fit = candidate
        } else upper = size
    }
    return PreparedOverlay(label, text, fit.paint, 0f, fit)
}
