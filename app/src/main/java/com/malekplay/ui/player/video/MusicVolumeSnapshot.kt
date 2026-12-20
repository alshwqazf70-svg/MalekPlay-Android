package com.malekplay.ui.player.video

import android.media.AudioManager

internal data class MusicVolumeSnapshot(val current: Int, val max: Int) {
    val fraction: Float get() = current.toFloat() / max
}

/** Read both values together: output routing and hardware buttons can change either. */
internal fun readMusicVolume(manager: AudioManager): MusicVolumeSnapshot {
    val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val current = manager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
    return MusicVolumeSnapshot(current, max)
}
