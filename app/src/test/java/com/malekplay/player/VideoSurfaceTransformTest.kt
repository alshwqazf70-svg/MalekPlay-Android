package com.malekplay.player

import android.content.Context
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import com.malekplay.ui.player.video.applyVideoSurfaceTransform
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class VideoSurfaceTransformTest {
    @Test fun videoZoomLeavesSubtitleSiblingAtNaturalSizeAndPosition() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val parent = FrameLayout(context)
        val surface = SurfaceView(context)
        val subtitles = SubtitleView(context)
        parent.addView(surface)
        parent.addView(subtitles)
        surface.layout(0, 0, 200, 100)
        applyVideoSurfaceTransform(surface, 2f, 500f, -500f)
        assertEquals(2f, surface.scaleX, 0f)
        assertEquals(100f, surface.translationX, 0f)
        assertEquals(-50f, surface.translationY, 0f)
        assertEquals(1f, parent.scaleX, 0f)
        assertEquals(1f, subtitles.scaleX, 0f)
        assertEquals(1f, subtitles.scaleY, 0f)
        assertEquals(0f, subtitles.translationY, 0f)
        surface.layout(0, 0, 100, 50)
        applyVideoSurfaceTransform(surface, 2f, 500f, -500f)
        assertEquals(50f, surface.translationX, 0f)
        assertEquals(-25f, surface.translationY, 0f)
        applyVideoSurfaceTransform(surface, 1f, 500f, -500f)
        assertEquals(1f, surface.scaleX, 0f)
        assertEquals(0f, surface.translationX, 0f)
        assertEquals(0f, surface.translationY, 0f)
    }
}
