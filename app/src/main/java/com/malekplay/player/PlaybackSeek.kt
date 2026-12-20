package com.malekplay.player

import androidx.media3.common.Player

/** Read and seek on the player looper, using Media3's immediate pending-position masking. */
internal fun seekWithFeedback(player: Player, deltaMs: Long): Long {
    if (!player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return 0L
    val before = player.currentPosition.coerceAtLeast(0L)
    val target = PlaybackValuePolicy.addSeekDelta(before, deltaMs)
        .coerceAtMost(player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE)
    player.seekTo(target)
    val observed = player.currentPosition.coerceAtLeast(0L) - before
    val requested = target - before
    // Playing time between the two reads must not inflate the seek announcement.
    return if (requested >= 0L) observed.coerceIn(0L, requested)
    else observed.coerceIn(requested, 0L)
}
