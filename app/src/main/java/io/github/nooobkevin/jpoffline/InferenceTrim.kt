package io.github.nooobkevin.jpoffline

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
