package com.malekplay.player

/**
 * Decides what the "next video" / "previous video" buttons may do.
 *
 * Why this exists: the player used to call `MediaController.seekToNext()` and
 * `MediaController.seekToPrevious()` directly.
 *
 *  * `seekToPrevious()` is *not* "go to the previous video". Media3's
 *    `BasePlayer.seekToPrevious()` restarts the current item whenever the
 *    playback position is beyond `getMaxSeekToPreviousPosition()` (3 s by
 *    default) — see `BasePlayer.seekToPrevious()`. On a TV episode the user
 *    almost always watches past 3 s, so the "previous" button silently replayed
 *    the same episode from 0 instead of moving back one episode.
 *  * `seekToNext()` is a no-op at the end of the queue and it is *also* a
 *    no-op while `REPEAT_MODE_ONE` is active (Media3 computes media-item
 *    navigation with repeat-mode ONE translated to OFF). The UI still showed
 *    an enabled button in those cases, so the tap looked like a bug: nothing
 *    happened, with no explanation.
 *
 * The fix is to move items with `seekToNextMediaItem()` /
 * `seekToPreviousMediaItem()` and to make the *decision* explicit, so the UI
 * can enable/disable honestly and the ViewModel can tell the viewer why a tap
 * did nothing instead of failing silently.
 */
internal object PlayerQueueNavigationPolicy {

    /** What a navigation request resolves to. */
    enum class Status {
        /** A media item transition is possible and should be performed. */
        MOVE,

        /** The player holds no media items at all (idle or stopped session). */
        UNAVAILABLE_EMPTY,

        /** Already on the last item and repeat is off (or repeat-one, no next item). */
        UNAVAILABLE_NO_NEXT,

        /** At the first item with repeat off, so there is nothing before this one. */
        UNAVAILABLE_NO_PREVIOUS,

        /** The session does not expose the seek command (e.g. a live/remote output). */
        UNAVAILABLE_COMMAND
    }

    fun decideNext(
        itemCount: Int,
        hasNextMediaItem: Boolean,
        canSeekToNextMediaItem: Boolean
    ): Status = when {
        itemCount <= 0 -> Status.UNAVAILABLE_EMPTY
        !canSeekToNextMediaItem -> Status.UNAVAILABLE_COMMAND
        !hasNextMediaItem -> Status.UNAVAILABLE_NO_NEXT
        else -> Status.MOVE
    }

    fun decidePrevious(
        itemCount: Int,
        hasPreviousMediaItem: Boolean,
        canSeekToPreviousMediaItem: Boolean
    ): Status = when {
        itemCount <= 0 -> Status.UNAVAILABLE_EMPTY
        !canSeekToPreviousMediaItem -> Status.UNAVAILABLE_COMMAND
        !hasPreviousMediaItem -> Status.UNAVAILABLE_NO_PREVIOUS
        else -> Status.MOVE
    }

    /**
     * The button state shown to the viewer.
     *
     * Kept separate from [decideNext] on purpose: an enabled button that does
     * nothing was the reported bug, so the enabled state must be derived from
     * exactly the same facts the action relies on.
     */
    fun canMoveNext(itemCount: Int, hasNextMediaItem: Boolean, commandAvailable: Boolean): Boolean =
        itemCount > 0 && hasNextMediaItem && commandAvailable

    fun canMovePrevious(
        itemCount: Int,
        hasPreviousMediaItem: Boolean,
        commandAvailable: Boolean
    ): Boolean = itemCount > 0 && hasPreviousMediaItem && commandAvailable
}
