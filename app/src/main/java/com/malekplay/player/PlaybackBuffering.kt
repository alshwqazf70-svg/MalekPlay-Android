package com.malekplay.player

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl

/**
 * Buffer limits for players that only ever decode local, already-decrypted media.
 *
 * [DefaultLoadControl] sizes its byte budget from the track types and from
 * whether the source looks local: 300 x 64 KiB for local video, 2000 x 64 KiB
 * (~125 MiB) otherwise. A player that only reads from the vault therefore never
 * needs the streaming budget, and pinning ~125 MiB of pooled buffers on a
 * low-RAM phone is pure waste. This helper pins those players to the same
 * local-playback budget Media3 itself chooses.
 *
 * It is deliberately NOT applied to the service's shared player: that instance
 * also plays WebDAV/HTTP streams, and overriding its budget globally would
 * remove Media3's ability to size buffers per source.
 */
@UnstableApi
internal object PlaybackBuffering {
    /** 300 x 64 KiB: the value DefaultLoadControl uses for local video buffering. */
    const val TARGET_BUFFER_BYTES: Int = 300 * C.DEFAULT_BUFFER_SEGMENT_SIZE

    fun newLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setTargetBufferBytes(TARGET_BUFFER_BYTES)
        .build()
}
