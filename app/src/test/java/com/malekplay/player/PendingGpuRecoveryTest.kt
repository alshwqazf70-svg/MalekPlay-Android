package com.malekplay.player

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class PendingGpuRecoveryTest {
    @Test fun replacementRunsOnlyLatestCallback() {
        val recovery = PendingGpuRecovery()
        val calls = mutableListOf<Int>()
        repeat(10) { value -> recovery.replace { calls.add(value) } }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(9), calls)
    }

    @Test fun cancellationAndDestructionPreventStaleCallbacks() {
        val recovery = PendingGpuRecovery()
        var calls = 0
        recovery.replace { calls++ }
        recovery.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, calls)
        recovery.replace { calls++ }
        recovery.close()
        recovery.replace { calls++ }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, calls)
    }
}
