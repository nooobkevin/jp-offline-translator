package io.github.nooobkevin.jpoffline

import java.io.File

internal enum class RepackCacheStatus(val label: String) {
    MISS("miss"), HIT("hit"), INVALID("invalid"), DISABLED("disabled");

    companion object {
        fun read(value: String) = entries.firstOrNull { it.label == value }
    }
}

internal fun clearPackedWeights(directory: File): Boolean {
    if (!directory.exists()) return true
    val files = directory.listFiles() ?: return false
    val packed = Regex("""weights-(?:[0-9]|1[0-5])(?:\.tmp)?""")
    return files.filter { packed.matches(it.name) }.map { it.delete() }.all { it }
}
