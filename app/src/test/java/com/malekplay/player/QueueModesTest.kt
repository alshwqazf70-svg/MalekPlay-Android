package com.malekplay.player

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class QueueModesTest {
    @Test fun rapidSeeksReadMedia3PendingPositionsWithoutWaitingForATicker() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        try {
            val item = MediaItem.fromUri("file:///seek.mp4")
            val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(
                60_000_000L, true, false, false, null, item
            )
            // A URL-only placeholder is unseekable until its format is known.
            // Supply a real seekable timeline without starting decoder playback.
            player.setMediaSource(object : androidx.media3.exoplayer.source.BaseMediaSource() {
                override fun getMediaItem() = item
                override fun getInitialTimeline() = timeline
                override fun prepareSourceInternal(listener: androidx.media3.datasource.TransferListener?) {
                    refreshSourceInfo(timeline)
                }
                override fun maybeThrowSourceInfoRefreshError() = Unit
                override fun createPeriod(
                    id: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
                    allocator: androidx.media3.exoplayer.upstream.Allocator,
                    startPositionUs: Long
                ): androidx.media3.exoplayer.source.MediaPeriod = error("Playback is not prepared")
                override fun releasePeriod(period: androidx.media3.exoplayer.source.MediaPeriod) = Unit
                override fun releaseSourceInternal() = Unit
            })
            assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
            player.seekTo(3_000L)
            org.junit.Assert.assertEquals(10_000L, seekWithFeedback(player, 10_000L))
            org.junit.Assert.assertEquals(10_000L, seekWithFeedback(player, 10_000L))
            org.junit.Assert.assertEquals(23_000L, player.currentPosition)
            org.junit.Assert.assertEquals(-23_000L, seekWithFeedback(player, -30_000L))
            org.junit.Assert.assertEquals(0L, seekWithFeedback(player, -10_000L))
            player.seekTo(56_500L)
            // Media3 clamps to durationUs - 1, which truncates to 59,999 ms.
            org.junit.Assert.assertEquals(3_499L, seekWithFeedback(player, 10_000L))
            org.junit.Assert.assertEquals(59_999L, player.currentPosition)
            repeat(3) { org.junit.Assert.assertEquals(0L, seekWithFeedback(player, 10_000L)) }
        } finally {
            player.release()
        }
    }

    @Test fun actualMedia3RepeatAndShuffleNavigationSemantics() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        try {
            assertFalse(player.hasNextMediaItem())
            assertFalse(player.hasPreviousMediaItem())
            player.setMediaItems(List(3) { MediaItem.fromUri("file:///item$it.mp4") })
            player.seekTo(2, 0)
            assertFalse(player.hasNextMediaItem())
            player.repeatMode = Player.REPEAT_MODE_ALL
            assertTrue(player.hasNextMediaItem())
            player.seekTo(0, 0)
            assertTrue(player.hasPreviousMediaItem())
            player.repeatMode = Player.REPEAT_MODE_ONE
            assertFalse(player.hasPreviousMediaItem())
            assertTrue(player.hasNextMediaItem())
            player.repeatMode = Player.REPEAT_MODE_ALL
            listOf(true, false).forEach {
                player.shuffleModeEnabled = it
                assertTrue(player.hasNextMediaItem())
                assertTrue(player.hasPreviousMediaItem())
            }
            player.setMediaItem(MediaItem.fromUri("file:///only.mp4"))
            player.repeatMode = Player.REPEAT_MODE_ONE
            assertFalse(player.hasNextMediaItem())
            assertFalse(player.hasPreviousMediaItem())
            player.repeatMode = Player.REPEAT_MODE_ALL
            assertTrue(player.hasNextMediaItem())
            assertTrue(player.hasPreviousMediaItem())
            player.clearMediaItems()
            assertFalse(player.hasNextMediaItem())
            assertFalse(player.hasPreviousMediaItem())
        } finally {
            player.release()
        }
    }
}
