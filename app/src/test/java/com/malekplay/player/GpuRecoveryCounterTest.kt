package com.malekplay.player

import com.malekplay.ui.player.GpuRecoveryCounter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuRecoveryCounterTest {
    @Test fun openingAndReconnectingDoNotReplayOldRecovery() {
        val counter = GpuRecoveryCounter()
        assertFalse(counter.update(null))
        assertFalse(counter.update(-1))
        assertFalse(counter.update(7))
        assertFalse(counter.update(7))
        assertTrue(counter.update(8))
        counter.reset()
        assertFalse(counter.update(8))
        assertTrue(counter.update(9))
    }

    @Test fun serviceResetEstablishesANewBaseline() {
        val counter = GpuRecoveryCounter()
        assertFalse(counter.update(4))
        assertFalse(counter.update(0))
        assertFalse(counter.update(0))
        assertTrue(counter.update(1))
        assertFalse(counter.update(1))
    }
}
