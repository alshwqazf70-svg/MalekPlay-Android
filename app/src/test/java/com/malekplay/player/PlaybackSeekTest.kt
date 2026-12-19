package com.malekplay.player

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSeekTest {
    private class Playback(var position: Long, val duration: Long, val seekable: Boolean = true) {
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> position
                "getDuration" -> duration
                "isCommandAvailable" -> seekable
                "seekTo" -> { position = args!![0] as Long; null }
                else -> error("Unexpected player call: ${method.name}")
            }
        } as Player
    }

    @Test fun repeatedForwardSeeksUseLivePendingPosition() {
        val playback = Playback(56_500, 60_000)
        assertEquals(3_500L, seekWithFeedback(playback.player, 10_000))
        repeat(5) { assertEquals(0L, seekWithFeedback(playback.player, 10_000)) }
    }

    @Test fun repeatedBackwardSeeksStopAtStart() {
        val playback = Playback(12_500, 60_000)
        assertEquals(-10_000L, seekWithFeedback(playback.player, -10_000))
        assertEquals(-2_500L, seekWithFeedback(playback.player, -10_000))
        assertEquals(0L, seekWithFeedback(playback.player, -10_000))
    }

    @Test fun shortMediaUnknownDurationAndUnavailableCommands() {
        assertEquals(900L, seekWithFeedback(Playback(100, 1_000).player, 10_000))
        assertEquals(10_000L, seekWithFeedback(Playback(100, -1).player, 10_000))
        assertEquals(0L, seekWithFeedback(Playback(100, 60_000, false).player, 10_000))
    }
}
