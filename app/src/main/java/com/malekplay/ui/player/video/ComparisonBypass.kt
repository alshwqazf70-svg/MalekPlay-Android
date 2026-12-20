package com.malekplay.ui.player.video

/** Always restore enhancement on release, gesture cancellation or sheet disposal. */
internal inline fun withComparisonBypass(onChange: (Boolean) -> Unit, awaitRelease: () -> Unit) {
    onChange(true)
    try {
        awaitRelease()
    } finally {
        onChange(false)
    }
}
