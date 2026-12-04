package io.github.nooobkevin.jpoffline

internal const val JANK_HEADER = "畫面卡頓（錯過 N 幀）"
internal const val JANK_HINT = "計算翻譯期間畫面未能及時繪製的幀數，用來衡量卡頓。"

internal data class TranslationFrameResult(val frames: Int, val janky: Int, val reportsDropped: Int) {
    fun label() = "畫面卡頓（錯過 $janky 幀）"
}

internal class TranslationFrames {
    private var start = 0L
    private var frames = 0
    private var janky = 0
    private var reportsDropped = 0

    @Synchronized
    fun begin(now: Long) {
        start = now
        frames = 0
        janky = 0
        reportsDropped = 0
    }

    @Synchronized
    fun record(vsync: Long, duration: Long, deadline: Long, dropped: Int) {
        if (start == 0L || vsync < start || duration < 0 || deadline <= 0) return
        frames++
        if (duration >= deadline) janky++
        reportsDropped += dropped
    }

    @Synchronized
    fun finish(): TranslationFrameResult {
        start = 0L
        return TranslationFrameResult(frames, janky, reportsDropped)
    }
}

internal class UpdateThrottle(private val intervalMs: Long = 100L) {
    private var last: Long? = null

    fun ready(now: Long): Boolean {
        if (last?.let { now - it < intervalMs } == true) return false
        last = now
        return true
    }
}
