package io.github.nooobkevin.jpoffline

import android.content.ComponentCallbacks2

@Suppress("DEPRECATION")
internal fun shouldReleaseInference(level: Int): Boolean =
    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE

internal class InferenceTrim {
    private var active = false
    private var pending = false

    fun begin() {
        check(!active)
        active = true
    }

    fun request(): Boolean {
        if (!active) return true
        pending = true
        return false
    }

    fun end(): Boolean {
        check(active)
        active = false
        return pending.also { pending = false }
    }
}
