package com.malekplay.ui.player.video

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure gesture math shared by the player's touch loop and settings.
 *
 * Keeping this outside the composable makes the swipe response, the tap
 * disambiguation window and the seek-ripple accumulation unit-testable, and it
 * prevents the three of them from drifting apart (a ripple that reported +10s
 * while the player actually moved +4.2s was one of the reported symptoms).
 */
internal object PlayerGesturePolicy {

    /**
     * Tap disambiguation window.
     *
     * Material's default (300 ms) is measured from the first tap's *release*,
     * not from its press. Measuring from the press made the second tap of a
     * deliberate double tap easily fall outside the window, so double-tap-to-seek
     * then read as two single taps that toggled the chrome twice.
     */
    const val DOUBLE_TAP_TIMEOUT_MS = 320L

    /** A second tap must land within this distance of the first to count as a double tap. */
    const val DOUBLE_TAP_SLOP_DP = 48f

    /** Long press starts here; shorter than the platform default so "hold to 2x" feels instant. */
    const val LONG_PRESS_MS = 420L

    /**
     * Horizontal travel (fraction of the surface width) that maps to
     * [FULL_SWIPE_SEEK_MS]. A full-width swipe therefore covers two minutes.
     */
    const val FULL_SWIPE_SEEK_MS = 120_000L

    /** Reference half-travel point for quick sensitivity: a half-width swipe maps to it. */
    const val QUICK_SWIPE_SEEK_MS = 60_000L

    /** Default double-tap step when the user has not chosen one. */
    const val DEFAULT_DOUBLE_TAP_SEEK_MS = 10_000L

    /** Selectable double-tap steps, in seconds. */
    val DOUBLE_TAP_SEEK_SECONDS = listOf(5, 10, 15, 30)

    /** Extremes offered by the seek sensitivity setting. */
    private const val MIN_FULL_SWIPE_MS = 30_000L
    private const val MAX_FULL_SWIPE_MS = 600_000L

    /**
     * How much playback time a horizontal swipe of [dxFraction] of the width
     * should add. Sub-pixel jitter is ignored so a tiny vertical-dominant drag
     * cannot nudge the position by a few milliseconds.
     */
    fun horizontalSeekMs(
        dxFraction: Float,
        quickSensitivity: Boolean,
        fullSwipeMs: Long = FULL_SWIPE_SEEK_MS
    ): Long {
        if (!dxFraction.isFinite()) return 0L
        // 0.0008 of the width is roughly one pixel on a 1200 px surface.
        if (abs(dxFraction) < 0.0008f) return 0L
        val span = fullSwipeMs.coerceIn(MIN_FULL_SWIPE_MS, MAX_FULL_SWIPE_MS)
        // Quick mode reaches the same playback range with half the travel, so a
        // given drag must produce *more* time, not less.
        val perFraction = if (quickSensitivity) {
            span * FULL_SWIPE_SEEK_MS / QUICK_SWIPE_SEEK_MS
        } else {
            span
        }
        return (dxFraction * perFraction).roundToLong()
    }

    /**
     * Vertical drag sensitivity. A full-height drag covers the remaining range,
     * so a short flick still feels responsive on tall phones while the clamp
     * prevents the tiny residual movement at the start of a gesture from jumping.
     */
    fun verticalDelta(dyFraction: Float): Float {
        if (!dyFraction.isFinite()) return 0f
        if (abs(dyFraction) < 0.0008f) return 0f
        // A little over full range so the user does not have to drag edge to edge.
        return (dyFraction * 1.25f).coerceIn(-1f, 1f)
    }

    /** The pointer loop normalizes upward travel to a positive fraction. */
    fun verticalSeekMs(upwardFraction: Float): Long =
        (verticalDelta(upwardFraction) * FULL_SWIPE_SEEK_MS).roundToLong()

    /**
     * Clamps a running seek preview so the ripple can never announce a target
     * outside the media, which previously produced labels like "-00:00" while
     * the player itself correctly stopped at zero.
     */
    fun clampSeekPreview(
        positionMs: Long,
        pendingDeltaMs: Long,
        durationMs: Long
    ): Long {
        val target = positionMs + pendingDeltaMs
        val lower = 0L
        val upper = if (durationMs > 0L) durationMs else Long.MAX_VALUE
        return target.coerceIn(lower, upper)
    }

    /**
     * Time the double-tap ripple should announce.
     *
     * Earlier the ripple accumulated a whole step per tap even when the player
     * clamped the seek at the end of the video, so the badge kept counting past
     * the real position. This returns the distance the player can actually move.
     */
    fun effectiveDoubleTapSeekMs(
        positionMs: Long,
        durationMs: Long,
        stepMs: Long,
        forward: Boolean
    ): Long {
        if (stepMs <= 0L) return 0L
        val target = if (forward) {
            clampSeekPreview(positionMs, stepMs, durationMs)
        } else {
            clampSeekPreview(positionMs, -stepMs, durationMs)
        }
        return target - positionMs
    }

    fun doubleTapStepMs(seconds: Int): Long =
        if (seconds in DOUBLE_TAP_SEEK_SECONDS) seconds * 1000L else DEFAULT_DOUBLE_TAP_SEEK_MS

    fun sanitizeFullSwipeMs(value: Long): Long =
        value.coerceIn(MIN_FULL_SWIPE_MS, MAX_FULL_SWIPE_MS)
}
