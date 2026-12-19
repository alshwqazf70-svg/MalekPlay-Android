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
