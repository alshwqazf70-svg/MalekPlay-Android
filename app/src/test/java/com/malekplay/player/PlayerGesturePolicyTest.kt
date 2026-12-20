package com.malekplay.player

import com.malekplay.ui.player.video.PlayerGesturePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gesture math that drives the player's touch loop.
 *
 * These cover the reported mis-behaviours: a double-tap badge that counted past
 * the end of the media, a stepped double tap that ignored the user's chosen
 * length, and swipes whose direction/response felt inverted.
 */
class PlayerGesturePolicyTest {

    // ------------------------------------------------------- horizontal swipe

    @Test fun fullWidthSwipeCoversTwoMinutesByDefault() {
        assertEquals(
            PlayerGesturePolicy.FULL_SWIPE_SEEK_MS,
            PlayerGesturePolicy.horizontalSeekMs(1f, quickSensitivity = false)
        )
        assertEquals(
            -PlayerGesturePolicy.FULL_SWIPE_SEEK_MS,
            PlayerGesturePolicy.horizontalSeekMs(-1f, quickSensitivity = false)
        )
    }

    @Test fun quickSensitivityDoublesTheSeekForTheSameTravel() {
        val normal = PlayerGesturePolicy.horizontalSeekMs(0.25f, quickSensitivity = false)
        val quick = PlayerGesturePolicy.horizontalSeekMs(0.25f, quickSensitivity = true)
        // The same finger travel must cover twice the playback time.
        assertEquals(normal * 2, quick)
        // And half the travel now covers the normal full-width range.
        assertEquals(
            PlayerGesturePolicy.FULL_SWIPE_SEEK_MS,
            PlayerGesturePolicy.horizontalSeekMs(0.5f, quickSensitivity = true)
        )
    }

    @Test fun subPixelJitterDoesNotMovePlayback() {
        assertEquals(0L, PlayerGesturePolicy.horizontalSeekMs(0.0001f, quickSensitivity = false))
        assertEquals(0L, PlayerGesturePolicy.horizontalSeekMs(Float.NaN, quickSensitivity = false))
        assertEquals(0L, PlayerGesturePolicy.horizontalSeekMs(Float.POSITIVE_INFINITY, quickSensitivity = false))
    }

    @Test fun horizontalDirectionMatchesFingerDirection() {
        assertTrue(PlayerGesturePolicy.horizontalSeekMs(0.5f, quickSensitivity = false) > 0)
        assertTrue(PlayerGesturePolicy.horizontalSeekMs(-0.5f, quickSensitivity = false) < 0)
    }

    // --------------------------------------------------------- vertical swipe

    @Test fun verticalUpIncreasesAndDownDecreases() {
        assertTrue(PlayerGesturePolicy.verticalDelta(0.4f) > 0f)
        assertTrue(PlayerGesturePolicy.verticalDelta(-0.4f) < 0f)
        assertEquals(0f, PlayerGesturePolicy.verticalDelta(0.0001f), 0.000001f)
        assertTrue(PlayerGesturePolicy.verticalSeekMs(0.4f) > 0L)
        assertTrue(PlayerGesturePolicy.verticalSeekMs(-0.4f) < 0L)
        assertEquals(0L, PlayerGesturePolicy.verticalSeekMs(Float.NaN))
        assertEquals(0L, PlayerGesturePolicy.verticalSeekMs(0.0001f))
    }

    @Test fun verticalDeltaIsClampedToTheFullRange() {
        assertTrue(PlayerGesturePolicy.verticalDelta(10f) <= 1f)
        assertTrue(PlayerGesturePolicy.verticalDelta(-10f) >= -1f)
    }

    // ------------------------------------------------------- seek preview HUD

    @Test fun seekPreviewNeverLeavesTheMedia() {
        // Swiping further back than the current position previews the start,
        // which is what "swipe back to cancel" looks like on screen.
        assertEquals(
            0L,
            PlayerGesturePolicy.clampSeekPreview(
                positionMs = 5_000L,
                pendingDeltaMs = -30_000L,
                durationMs = 60_000L
            )
        )
        // 5s - 1s = 4s: a small rewind is applied exactly, not rounded away.
        assertEquals(
            4_000L,
            PlayerGesturePolicy.clampSeekPreview(
                positionMs = 5_000L,
                pendingDeltaMs = -1_000L,
                durationMs = 60_000L
            )
        )
        assertEquals(
            60_000L,
            PlayerGesturePolicy.clampSeekPreview(
                positionMs = 55_000L,
                pendingDeltaMs = 30_000L,
                durationMs = 60_000L
            )
        )
        // Unknown duration must not collapse the preview to zero.
        assertEquals(
            25_000L,
            PlayerGesturePolicy.clampSeekPreview(
                positionMs = 10_000L,
                pendingDeltaMs = 15_000L,
                durationMs = 0L
            )
        )
    }

    @Test fun doubleTapReportsOnlyTheDistanceActuallyTravelled() {
        // Near the end of the media the step is truncated, not advertised as +10s.
        assertEquals(
            4_000L,
            PlayerGesturePolicy.effectiveDoubleTapSeekMs(
                positionMs = 56_000L,
                durationMs = 60_000L,
                stepMs = 10_000L,
                forward = true
            )
        )
        // At the very start a rewind step does nothing.
        assertEquals(
            0L,
            PlayerGesturePolicy.effectiveDoubleTapSeekMs(
                positionMs = 0L,
                durationMs = 60_000L,
                stepMs = 10_000L,
                forward = false
            )
        )
        // Mid-media the full step is available in both directions.
        assertEquals(
            -10_000L,
            PlayerGesturePolicy.effectiveDoubleTapSeekMs(
                positionMs = 30_000L,
                durationMs = 60_000L,
                stepMs = 10_000L,
                forward = false
            )
        )
    }

    // ------------------------------------------------------------- tap timing

    @Test fun doubleTapStepHonoursTheUserChoiceAndStaysBounded() {
        assertEquals(5_000L, PlayerGesturePolicy.doubleTapStepMs(5))
        assertEquals(10_000L, PlayerGesturePolicy.doubleTapStepMs(10))
        assertEquals(15_000L, PlayerGesturePolicy.doubleTapStepMs(15))
        assertEquals(30_000L, PlayerGesturePolicy.doubleTapStepMs(30))
        listOf(Int.MIN_VALUE, -1, 0, 1, 7, 20, 31, 120, Int.MAX_VALUE).forEach {
            assertEquals(10_000L, PlayerGesturePolicy.doubleTapStepMs(it))
        }
    }

    @Test fun doubleTapWindowIsMeasuredFromReleaseAndLongerThanMaterialDefault() {
        // 300 ms from the press frequently expired before the second tap; the
        // window is now counted from the release and is slightly wider.
        assertTrue(PlayerGesturePolicy.DOUBLE_TAP_TIMEOUT_MS >= 300L)
        assertTrue(PlayerGesturePolicy.DOUBLE_TAP_TIMEOUT_MS <= 400L)
        assertTrue(PlayerGesturePolicy.LONG_PRESS_MS < 500L)
    }

    @Test fun swipeSensitivityIsBoundedToUsableExtremes() {
        assertEquals(30_000L, PlayerGesturePolicy.sanitizeFullSwipeMs(1_000L))
        assertEquals(600_000L, PlayerGesturePolicy.sanitizeFullSwipeMs(9_000_000L))
        assertEquals(120_000L, PlayerGesturePolicy.sanitizeFullSwipeMs(120_000L))
    }
}
