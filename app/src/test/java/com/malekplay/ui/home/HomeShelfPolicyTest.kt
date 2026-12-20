package com.malekplay.ui.home

import android.net.Uri
import com.malekplay.domain.model.LibraryItem
import com.malekplay.domain.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Home shelf decisions.
 *
 * Each test targets a defect that was visible on a real device: a finished
 * video parked in the hero, a duplicated poster between the hero and the
 * "recently added" rail, and an "empty library" card shown over a populated
 * library while Room was still emitting.
 */
@RunWith(RobolectricTestRunner::class)
class HomeShelfPolicyTest {

    private fun item(
        id: String,
        durationMs: Long = 600_000L,
        positionMs: Long = 0L,
        completed: Boolean = false
    ) = LibraryItem(
        media = MediaItem(
            id = id,
            uri = Uri.parse("content://media/$id"),
            title = id,
            durationMs = durationMs,
            sizeBytes = 1L,
            addedAtMs = 1L,
            mimeType = "video/mp4",
            isVideo = true,
            folderPath = "/movies",
            folderName = "movies",
            artist = null,
            album = null,
            albumId = null,
            artistId = null,
            genre = null,
            width = 1920,
            height = 1080,
            bitrate = 1L
        ),
        positionMs = positionMs,
        isCompleted = completed
    )

    @Test fun heroIgnoresACompletedResumeEntry() {
        val finished = item("finished", positionMs = 600_000L, completed = true)
        val fresh = item("fresh")

        val hero = HomeShelfPolicy.heroItem(listOf(finished), listOf(fresh))

        assertEquals("fresh", hero?.media?.id)
        assertFalse(HomeShelfPolicy.heroIsResume(listOf(finished), listOf(fresh)))
    }

    @Test fun heroPromotesARealResumeEntry() {
        val resumable = item("episode-2", positionMs = 120_000L)
        val older = item("episode-1")

        val hero = HomeShelfPolicy.heroItem(listOf(resumable), listOf(older))

        assertEquals("episode-2", hero?.media?.id)
        assertTrue(HomeShelfPolicy.heroIsResume(listOf(resumable), listOf(older)))
    }

    @Test fun heroIsNullForAnEmptyLibrary() {
        assertNull(HomeShelfPolicy.heroItem(emptyList(), emptyList()))
        assertFalse(HomeShelfPolicy.heroIsResume(emptyList(), emptyList()))
    }

    @Test fun recentRailDoesNotRepeatTheHeroPoster() {
        val videos = (1..3).map { item("v$it") }

        val rail = HomeShelfPolicy.recentItems(videos, heroId = "v1")

        assertEquals(listOf("v2", "v3"), rail.map { it.media.id })
    }

    @Test fun recentRailKeepsItsLengthCap() {
        val videos = (1..20).map { item("v$it") }

        val rail = HomeShelfPolicy.recentItems(videos, heroId = null)

        assertEquals(HomeShelfPolicy.RECENT_LIMIT, rail.size)
    }

    @Test fun aOneVideoLibraryEmptiesTheRailAfterHeroDedup() {
        // The rail must become empty rather than show the hero a second time.
        val videos = listOf(item("only"))

        val rail = HomeShelfPolicy.recentItems(videos, heroId = "only")

        assertTrue(rail.isEmpty())
    }

    @Test fun aOneVideoLibraryDoesNotClaimThereAreNoVideos() {
        // Regression: the rail is empty only because the single poster went to
        // the hero. Saying "no recent videos" while that poster is on screen
        // right above the card was simply wrong.
        val only = item("only")
        val shelf = HomeShelfPolicy.buildShelf(
            continueWatching = emptyList(),
            videos = listOf(only),
            audioRows = 0,
            videoCount = 1,
            audioCount = 0,
            libraryIsEmpty = false
        )

        assertEquals("only", shelf.heroItem?.media?.id)
        assertTrue(shelf.recentItems.isEmpty())
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY_HAS_VIDEO,
            shelf.recentEmptyState
        )
    }

    @Test fun continueWatchingHidesCompletedEntries() {
        val entries = listOf(
            item("a", positionMs = 30_000L),
            item("b", positionMs = 600_000L, completed = true),
            item("c", positionMs = 0L)
        )

        val visible = HomeShelfPolicy.continueWatchingItems(entries)

        assertEquals(listOf("a"), visible.map { it.media.id })
        assertTrue(HomeShelfPolicy.shouldShowContinueWatching(entries))
        assertFalse(HomeShelfPolicy.shouldShowContinueWatching(listOf(entries[1])))
    }

    @Test fun emptyStateDistinguishesAnEmptyLibraryFromAnEmptyVideoFilter() {
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY,
            HomeShelfPolicy.recentEmptyState(emptyList(), libraryIsEmpty = true)
        )
        // No videos, but the library is not empty: an audio-only library.
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.EMPTY_VIDEOS,
            HomeShelfPolicy.recentEmptyState(emptyList(), libraryIsEmpty = false)
        )
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.NONE,
            HomeShelfPolicy.recentEmptyState(listOf(item("x")), libraryIsEmpty = false)
        )
        // The hero carries the only video: neither "empty" message is true.
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY_HAS_VIDEO,
            HomeShelfPolicy.recentEmptyState(
                emptyList(),
                libraryIsEmpty = false,
                heroIsVideoInLibrary = true
            )
        )
        // An empty library outranks the hero note: there is nothing at all.
        assertEquals(
            HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY,
            HomeShelfPolicy.recentEmptyState(
                emptyList(),
                libraryIsEmpty = true,
                heroIsVideoInLibrary = true
            )
        )
    }

    @Test fun coldStartDoesNotClaimAnEmptyLibrary() {
        val shelf = HomeShelfPolicy.buildShelf(
            continueWatching = emptyList(),
            videos = emptyList(),
            audioRows = 0,
            videoCount = 0,
            audioCount = 0,
            libraryIsEmpty = true,
            dataSettled = false
        )

        assertEquals(HomeShelfPolicy.RecentEmptyState.NONE, shelf.recentEmptyState)
    }

    @Test fun settledEmptyLibraryStillExplainsItself() {
        val shelf = HomeShelfPolicy.buildShelf(
            continueWatching = emptyList(),
            videos = emptyList(),
            audioRows = 0,
            videoCount = 0,
            audioCount = 0,
            libraryIsEmpty = true,
            dataSettled = true
        )

        assertEquals(HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY, shelf.recentEmptyState)
    }

    @Test fun audioSectionFollowsEitherSignal() {
        assertTrue(HomeShelfPolicy.shouldShowAudio(audioCount = 0, audioRows = 3))
        assertTrue(HomeShelfPolicy.shouldShowAudio(audioCount = 7, audioRows = 0))
        assertFalse(HomeShelfPolicy.shouldShowAudio(audioCount = 0, audioRows = 0))
        // The subtitle prefers the real aggregate so it never under-reports.
        assertEquals(7, HomeShelfPolicy.audioCountForSubtitle(audioCount = 7, audioRows = 0))
        assertEquals(3, HomeShelfPolicy.audioCountForSubtitle(audioCount = 0, audioRows = 3))
    }

    @Test fun subtitlesNeverShowTheRailPageSizeAsTheLibrarySize() {
        val videos = (1..12).map { item("v$it") }

        assertEquals(
            HomeShelfPolicy.videoCountForSubtitle(videoCount = 400, videos = videos),
            400
        )
        // When the aggregate is not ready yet, fall back to what we can see.
        assertEquals(
            HomeShelfPolicy.videoCountForSubtitle(videoCount = 0, videos = videos),
            12
        )
    }

    @Test fun buildShelfAgreesWithItsParts() {
        val resume = item("resume", positionMs = 60_000L)
        val videos = listOf(resume, item("next"))

        val shelf = HomeShelfPolicy.buildShelf(
            continueWatching = listOf(resume),
            videos = videos,
            audioRows = 0,
            videoCount = 2,
            audioCount = 0,
            libraryIsEmpty = false
        )

        assertEquals("resume", shelf.heroItem?.media?.id)
        assertTrue(shelf.heroIsResume)
        assertEquals(listOf("resume"), shelf.continueWatching.map { it.media.id })
        assertEquals(listOf("next"), shelf.recentItems.map { it.media.id })
    }
}
