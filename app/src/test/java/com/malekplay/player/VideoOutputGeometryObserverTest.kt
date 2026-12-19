package com.malekplay.player

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.malekplay.ui.player.video.VideoOutputGeometryObserver
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class VideoOutputGeometryObserverTest {
    @Test fun reportsRealLayoutChangesDeduplicatesAndReleasesListeners() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val parent = FrameLayout(activity.get())
            val surface = View(activity.get())
            parent.addView(surface)
            activity.get().setContentView(parent)
            shadowOf(Looper.getMainLooper()).idle()
            val reports = mutableListOf<Pair<Int, Int>>()
            val observer = VideoOutputGeometryObserver(surface) { w, h, _, _ -> reports += w to h }
            shadowOf(Looper.getMainLooper()).idle()
            surface.layout(0, 0, 640, 360)
            assertEquals(640 to 360, reports.last())
            val count = reports.size
            surface.layout(10, 10, 650, 370)
            assertEquals(count, reports.size)
            surface.layout(0, 0, 360, 640)
            assertEquals(360 to 640, reports.last())
            parent.removeView(surface)
            assertEquals(0 to 0, reports.last())
            observer.close()
            val closedCount = reports.size
            parent.addView(surface)
            surface.layout(0, 0, 320, 180)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(closedCount, reports.size)
        } finally { activity.pause().stop().destroy() }
    }
}
