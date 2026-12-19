package com.malekplay.player

import com.malekplay.ui.player.video.GesturePressRelease
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class GesturePressReleaseTest {
    @Test fun cancellationRestoresSpeedEvenIfPinWasArmed() = runBlocking {
        var speed = 1.25f
        var releases = 0
        val press = GesturePressRelease { cancelled ->
            assertTrue(cancelled)
            speed = 1.25f
            releases++
        }
        val hold = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                press.begin { speed = 2.5f }
                awaitCancellation()
            } finally { press.finish(cancelled = true) }
        }
        assertEquals(2.5f, speed, 0f)
        hold.cancelAndJoin()
        assertEquals(1.25f, speed, 0f)
        assertEquals(1, releases)
    }

    @Test fun normalReleaseAndFollowingCleanupNotifyOnlyOnce() {
        val events = mutableListOf<Boolean>()
        val press = GesturePressRelease { events += it }
        try {
            press.begin { }
            press.finish(cancelled = false)
        } finally { press.finish(cancelled = true) }
        assertEquals(listOf(false), events)
    }

    @Test fun throwingPressStillReceivesCancellationCleanup() {
        var released = false
        val press = GesturePressRelease { released = it }
        assertThrows(IllegalStateException::class.java) {
            try {
                press.begin { throw IllegalStateException() }
            } finally { press.finish(cancelled = true) }
        }
        assertTrue(released)
    }
}
