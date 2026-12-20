package com.malekplay.ui.player

/** Connection-local baseline: initial synchronization and service resets are silent. */
internal class GpuRecoveryCounter {
    private var previous: Int? = null

    fun reset() { previous = null }

    fun update(count: Int?): Boolean {
        if (count == null || count < 0) return false
        val old = previous
        previous = count
        return old != null && count > old
    }
}
