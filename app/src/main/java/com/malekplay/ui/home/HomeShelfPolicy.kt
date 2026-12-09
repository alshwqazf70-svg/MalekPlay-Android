package com.malekplay.ui.home

import com.malekplay.domain.model.LibraryItem

/**
 * The rules the home screen uses to decide what its rails show.
 *
 * These decisions used to live inline in the composable as `firstOrNull()` and
 * `take(12)` calls, which hid three real defects:
 *
 *  1. The hero reused `continueWatching.firstOrNull()` without checking that
 *     the item is actually resumable, so a nearly finished video could sit in
 *     the hero with a full progress bar.
 *  2. "Recently added" repeated the poster the hero was already showing, which
 *     reads like a rendering bug on a phone screen.
 *  3. The empty state compared `videos` against `allMedia` — two independent
 *     database flows that can briefly disagree, flashing "no videos" over a
 *     library that is not empty.
 *
 * Keeping the rules pure makes them unit testable and leaves the composable
 * responsible only for layout.
 */
internal object HomeShelfPolicy {

    /** How many posters the "recently added" rail shows. */
    const val RECENT_LIMIT = 12

    /**
     * Picks the hero item.
     *
     * A resume entry is only promoted when it is genuinely in progress;
     * completed items belong to the library, not to the hero.
     */
    fun heroItem(
        continueWatching: List<LibraryItem>,
        videos: List<LibraryItem>
    ): LibraryItem? = continueWatching.firstOrNull { it.isInProgress } ?: videos.firstOrNull()

    /** True only when the hero is showing a genuinely resumable item. */
    fun heroIsResume(
        continueWatching: List<LibraryItem>,
        videos: List<LibraryItem>
    ): Boolean {
        val hero = heroItem(continueWatching, videos) ?: return false
        return hero.isInProgress && continueWatching.any { it.media.id == hero.media.id }
    }

    /**
     * The "recently added" rail, without the poster already shown in the hero.
     *
     * Filtering can legitimately empty the rail (a library with one video).
     * The caller must then render the empty state instead of an empty rail.
     */
    fun recentItems(videos: List<LibraryItem>, heroId: String?): List<LibraryItem> =
        videos.filterNot { heroId != null && it.media.id == heroId }.take(RECENT_LIMIT)

    /** True when the "continue watching" section has anything worth showing. */
    fun shouldShowContinueWatching(continueWatching: List<LibraryItem>): Boolean =
        continueWatching.any { it.isInProgress }

    /** The resume rail, using the same resumable rule as the hero. */
    fun continueWatchingItems(continueWatching: List<LibraryItem>): List<LibraryItem> =
        continueWatching.filter { it.isInProgress }

    /**
     * Decides which empty state (if any) the recent section needs.
     *
     * @param railItems what [recentItems] returned.
     * @param libraryIsEmpty taken from the same snapshot as the rails, so the
     *   message can never claim an empty library while rows exist.
     * @param heroIsVideoInLibrary true when the hero is itself a library video.
     *   A one-video library hands its only poster to the hero and leaves the rail
     *   empty; saying "no recent videos" *next to a visible video poster* was a
     *   second, quieter version of the same lie.
     */
    fun recentEmptyState(
        railItems: List<LibraryItem>,
        libraryIsEmpty: Boolean,
        heroIsVideoInLibrary: Boolean = false
    ): RecentEmptyState = when {
        railItems.isNotEmpty() -> RecentEmptyState.NONE
        libraryIsEmpty -> RecentEmptyState.EMPTY_LIBRARY
        heroIsVideoInLibrary -> RecentEmptyState.EMPTY_LIBRARY_HAS_VIDEO
        else -> RecentEmptyState.EMPTY_VIDEOS
    }

    enum class RecentEmptyState {
        NONE,

        /** Nothing at all in the library: offer the import action. */
        EMPTY_LIBRARY,

        /**
         * Videos exist but the only one is already in the hero. Neither "empty
         * library" nor "no recent videos" is true here, so the copy changes.
         */
        EMPTY_LIBRARY_HAS_VIDEO,

        /** Media exists but no videos at all (audio-only library). */
        EMPTY_VIDEOS
    }

    /** Everything the home screen needs, derived once from one set of inputs. */
    data class Shelf(
        val heroItem: LibraryItem?,
        val heroIsResume: Boolean,
        val continueWatching: List<LibraryItem>,
        val recentItems: List<LibraryItem>,
        val recentEmptyState: RecentEmptyState,
        val videoCountForSubtitle: Int,
        val audioCountForSubtitle: Int,
        val showAudioSection: Boolean
    )

    /**
     * Single entry point used by the composable.
     *
     * @param dataSettled false during the first moments of a cold start, when
     *   empty flows are still authoritative-looking but not yet meaningful.
     */
    fun buildShelf(
        continueWatching: List<LibraryItem>,
        videos: List<LibraryItem>,
        audioRows: Int,
        videoCount: Int,
        audioCount: Int,
        libraryIsEmpty: Boolean,
        dataSettled: Boolean = true
    ): Shelf {
        val hero = heroItem(continueWatching, videos)
        val recent = recentItems(videos, hero?.media?.id)
        // The hero counts as library content only when it is one of the library
        // videos we were handed, not when it came from "continue watching".
        val heroIsVideoInLibrary = hero != null && videos.any { it.media.id == hero.media.id }
        val emptyState = if (!dataSettled && recent.isEmpty()) {
            RecentEmptyState.NONE
        } else {
            recentEmptyState(recent, libraryIsEmpty, heroIsVideoInLibrary)
        }
        return Shelf(
            heroItem = hero,
            heroIsResume = heroIsResume(continueWatching, videos),
            continueWatching = continueWatchingItems(continueWatching),
            recentItems = recent,
            recentEmptyState = emptyState,
            videoCountForSubtitle = videoCountForSubtitle(videoCount, videos),
            audioCountForSubtitle = audioCountForSubtitle(audioCount, audioRows),
            showAudioSection = shouldShowAudio(audioCount, audioRows)
        )
    }

    /** The music section is shown when either signal reports audio content. */
    fun shouldShowAudio(audioCount: Int, audioRows: Int): Boolean = audioCount > 0 || audioRows > 0

    /** Subtitle for the music panel: the real count when it is known. */
    fun audioCountForSubtitle(audioCount: Int, audioRows: Int): Int =
        if (audioCount > 0) audioCount else audioRows

    /** Subtitle for the recent rail: the real library video count, not the page size. */
    fun videoCountForSubtitle(videoCount: Int, videos: List<LibraryItem>): Int =
        if (videoCount > 0) videoCount else videos.size
}
