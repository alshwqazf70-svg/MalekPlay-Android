package com.malekplay.player

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.malekplay.ui.player.video.readMusicVolume
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MusicVolumeSnapshotTest {
    @Test fun eachGestureStartsFromTheActualMusicStream() {
        val manager = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(AudioManager::class.java)
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)
        val first = readMusicVolume(manager)
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
        val second = readMusicVolume(manager)
        assertEquals(1, first.current)
        assertEquals(max, second.current)
        assertEquals(max, second.max)
        assertEquals(1f, second.fraction, 0f)
        assertTrue(first.fraction < second.fraction)
    }
}
