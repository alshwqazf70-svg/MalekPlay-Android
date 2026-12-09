package com.malekplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Next/previous navigation regressions.
 *
 * These encode the reported defect: the "next video" button was enabled but
 * did nothing, and "previous" restarted the same episode instead of moving
 * back one item.
 */
class PlayerQueueNavigationPolicyTest {

    @Test fun nextMovesWhenThereIsAnotherItem() {
        assertEquals(
            PlayerQueueNavigationPolicy.Status.MOVE,
            PlayerQueueNavigationPolicy.decideNext(
                itemCount = 5,
                hasNextMediaItem = true,
                canSeekToNextMediaItem = true
            )
        )
    }

    @Test fun lastItemReportsNoNextInsteadOfSilentlyIgnoringTheTap() {
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_NO_NEXT,
            PlayerQueueNavigationPolicy.decideNext(
                itemCount = 5,
                hasNextMediaItem = false,
                canSeekToNextMediaItem = true
            )
        )
    }

    @Test fun emptyPlaylistIsReportedSeparatelyFromTheEndOfTheQueue() {
        // A stopped/cast session has no items at all; telling the viewer
        // "this is the last video" there would be wrong.
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_EMPTY,
            PlayerQueueNavigationPolicy.decideNext(
                itemCount = 0,
                hasNextMediaItem = false,
                canSeekToNextMediaItem = true
            )
        )
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_EMPTY,
            PlayerQueueNavigationPolicy.decidePrevious(
                itemCount = 0,
                hasPreviousMediaItem = false,
                canSeekToPreviousMediaItem = true
            )
        )
    }

    @Test fun aDeniedCommandNeverPretendsToMove() {
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_COMMAND,
            PlayerQueueNavigationPolicy.decideNext(
                itemCount = 3,
                hasNextMediaItem = true,
                canSeekToNextMediaItem = false
            )
        )
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_COMMAND,
            PlayerQueueNavigationPolicy.decidePrevious(
                itemCount = 3,
                hasPreviousMediaItem = true,
                canSeekToPreviousMediaItem = false
            )
        )
    }

    @Test fun previousOnlyMovesWhenAnEarlierItemExists() {
        assertEquals(
            PlayerQueueNavigationPolicy.Status.MOVE,
            PlayerQueueNavigationPolicy.decidePrevious(
                itemCount = 3,
                hasPreviousMediaItem = true,
                canSeekToPreviousMediaItem = true
            )
        )
        assertEquals(
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_NO_PREVIOUS,
            PlayerQueueNavigationPolicy.decidePrevious(
                itemCount = 3,
                hasPreviousMediaItem = false,
                canSeekToPreviousMediaItem = true
            )
        )
    }

    @Test fun buttonStateMatchesTheActionItTriggers() {
        // Enabled states must be derived from the same facts as the action,
        // otherwise the button looks clickable and does nothing (the bug).
        assertFalse(
            PlayerQueueNavigationPolicy.canMoveNext(
                itemCount = 5,
                hasNextMediaItem = false,
                commandAvailable = true
            )
        )
        assertFalse(
            PlayerQueueNavigationPolicy.canMoveNext(
                itemCount = 0,
                hasNextMediaItem = true,
                commandAvailable = true
            )
        )
        assertFalse(
            PlayerQueueNavigationPolicy.canMoveNext(
                itemCount = 5,
                hasNextMediaItem = true,
                commandAvailable = false
            )
        )
        assertTrue(
            PlayerQueueNavigationPolicy.canMoveNext(
                itemCount = 5,
                hasNextMediaItem = true,
                commandAvailable = true
            )
        )
    }

    @Test fun singleItemQueueDisablesBothDirections() {
        assertFalse(
            PlayerQueueNavigationPolicy.canMoveNext(
                itemCount = 1,
                hasNextMediaItem = false,
                commandAvailable = true
            )
        )
        assertFalse(
            PlayerQueueNavigationPolicy.canMovePrevious(
                itemCount = 1,
                hasPreviousMediaItem = false,
                commandAvailable = true
            )
        )
    }
}
