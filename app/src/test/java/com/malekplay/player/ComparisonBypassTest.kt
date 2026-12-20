package com.malekplay.player

import com.malekplay.ui.player.video.withComparisonBypass
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class ComparisonBypassTest {
    @Test fun normalReleaseAndRepeatedPressesRestoreEnhancement() {
        val changes = mutableListOf<Boolean>()
        repeat(3) {
            withComparisonBypass({ changes.add(it) }) {
                assertEquals(true, changes.last())
            }
            assertEquals(false, changes.last())
        }
        assertEquals(listOf(true, false, true, false, true, false), changes)
    }

    @Test fun cancellationRestoresEnhancementAndPropagates() {
        val changes = mutableListOf<Boolean>()
        val cancelled = CancellationException("sheet disposed")
        try {
            withComparisonBypass({ changes.add(it) }) { throw cancelled }
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
        assertEquals(listOf(true, false), changes)
    }

    @Test fun cancelledGestureReturningNullStillRestoresEnhancement() {
        val changes = mutableListOf<Boolean>()
        withComparisonBypass({ changes.add(it) }) { null }
        assertEquals(listOf(true, false), changes)
    }
}
