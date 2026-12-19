package com.malekplay.player

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.malekplay.domain.model.PlayerSettings
import com.malekplay.ui.player.video.PlayerViewUpdateState
import com.malekplay.ui.player.video.composeSurfaceSyncEnabled
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlayerViewUpdateStateTest {
    @Test fun repeatedUpdatesAndUnrelatedSettingsDoNotReapplyPlayerOrSubtitles() {
        val view = CountingPlayerView(ApplicationProvider.getApplicationContext())
        val state = PlayerViewUpdateState()
        val settings = PlayerSettings()
        val fit = AspectRatioFrameLayout.RESIZE_MODE_FIT
        assertTrue(state.update(view, null, fit, settings, false))
        val initial = view.assignments
        repeat(20) { assertFalse(state.update(view, null, fit, settings, false)) }
        assertFalse(state.update(view, null, fit, settings.copy(rememberBrightness = false), false))
        assertEquals(initial, view.assignments)
        assertTrue(state.update(view, null, fit, settings.copy(subtitleBold = true), false))
        assertTrue(state.update(view, null, fit, settings.copy(subtitleSizeSp = 26), false))
        assertTrue(state.update(view, null, fit, settings.copy(subtitleBottomPadding = 12), false))
        assertTrue(state.update(view, null, fit, settings.copy(subtitleColor = 0xff00ff00), false))
        assertTrue(state.update(view, null, fit, settings.copy(subtitleBackground = false), false))
        val replacement = CountingPlayerView(ApplicationProvider.getApplicationContext())
        assertTrue(state.update(replacement, null, fit, settings, false))
        state.clear()
        assertTrue(state.update(replacement, null, fit, settings, false))
    }

    @Test fun resizeAndGoogleRoutingOnlyChangeTheirOwnViewProperties() {
        val view = CountingPlayerView(ApplicationProvider.getApplicationContext())
        val state = PlayerViewUpdateState()
        val settings = PlayerSettings()
        state.update(view, null, AspectRatioFrameLayout.RESIZE_MODE_FIT, settings, false)
        val initial = view.assignments
        assertFalse(state.update(view, null, AspectRatioFrameLayout.RESIZE_MODE_ZOOM, settings, true))
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, view.resizeMode)
        assertEquals(initial, view.assignments)
    }

    @Test fun composeWorkaroundTargetsOnlyAndroidFourteenNativeSurfaceViews() {
        assertTrue(composeSurfaceSyncEnabled(34, true, false))
        assertFalse(composeSurfaceSyncEnabled(34, true, true))
        assertFalse(composeSurfaceSyncEnabled(34, false, false))
        listOf(23, 28, 30, 33, 35, 36).forEach { assertFalse(composeSurfaceSyncEnabled(it, true, false)) }
    }

    private class CountingPlayerView(context: Context) : PlayerView(context) {
        var assignments = 0
        override fun setPlayer(player: Player?) {
            assignments++
            super.setPlayer(player)
        }
    }
}
