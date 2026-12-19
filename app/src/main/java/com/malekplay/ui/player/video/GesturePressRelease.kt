package com.malekplay.ui.player.video

/** Guarantees exactly one release, including cancellation or a throwing press callback. */
internal class GesturePressRelease(private val release: (cancelled: Boolean) -> Unit) {
    private var active = false

    fun begin(press: () -> Unit) {
        active = true
        press()
    }

    fun finish(cancelled: Boolean) {
        if (!active) return
        active = false
        release(cancelled)
    }
}
