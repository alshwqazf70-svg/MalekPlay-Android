package com.malekplay.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import java.time.Duration
import kotlinx.coroutines.Dispatchers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ServiceSleepTimerTest {
    @Test fun monotonicDeadlineSurvivesUiScopeAndClockJumps() {
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ui = CoroutineScope(SupervisorJob())
        var elapsed = 500L
        var pauses = 0
        var state = SleepTimerState()
        val timer = ServiceSleepTimer(service, { elapsed }, { state = it }, { pauses++ })
        try {
            timer.setMinutes(1)
            assertEquals(60_000L, state.remainingMs)
            ui.cancel()
            elapsed += 59_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(1_000L, state.remainingMs)
            assertEquals(0, pauses)
            elapsed += 1_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertFalse(state.active)
            assertEquals(1, pauses)
        } finally { timer.close(); service.cancel() }
    }

    @Test fun replacementCancellationEndOfItemAndShutdownAreSafe() {
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var elapsed = 0L
        var pauses = 0
        var state = SleepTimerState()
        val timer = ServiceSleepTimer(service, { elapsed }, { state = it }, { pauses++ })
        timer.setMinutes(1)
        timer.setMinutes(2)
        elapsed = 60_000
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(60_000L, state.remainingMs)
        timer.setEndOfItem()
        assertTrue(state.endOfItem)
        timer.onItemEnded() // Both STATE_ENDED and AUTO_TRANSITION use this entry point.
        timer.onItemEnded()
        assertEquals(1, pauses)
        assertFalse(state.active)
        timer.setMinutes(1)
        timer.cancel()
        elapsed += 1_000_000
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, pauses)
        timer.setEndOfItem()
        timer.close()
        timer.onItemEnded()
        timer.setMinutes(1)
        assertFalse(state.active)
        assertEquals(1, pauses)
        service.cancel()
    }
}
