package com.malekplay.ui.player.video

import android.graphics.Point
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View

/** Surface recreation, PiP, split-screen and external-display layouts all report through one owner. */
internal class VideoOutputGeometryObserver(
    private val surface: View,
    private val report: (width: Int, height: Int, displayWidth: Int, displayHeight: Int) -> Unit
) : AutoCloseable {
    private var closed = false
    private var lastGeometry: List<Int>? = null
    private val update = Runnable { publish() }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> publish() }
    private val attach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { surface.post(update) }
        override fun onViewDetachedFromWindow(view: View) { publish(available = false) }
    }
    private val holder = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) { publish() }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { publish() }
        override fun surfaceDestroyed(holder: SurfaceHolder) { publish(available = false) }
    }

    init {
        surface.addOnLayoutChangeListener(layout)
        surface.addOnAttachStateChangeListener(attach)
        (surface as? SurfaceView)?.holder?.addCallback(holder)
        surface.post(update)
    }

    private fun publish(available: Boolean = surface.isAttachedToWindow) {
        if (closed) return
        val displaySize = displayBounds()
        val geometry = listOf(
            if (available) surface.width else 0, if (available) surface.height else 0,
            displaySize.x, displaySize.y
        )
        if (geometry == lastGeometry) return
        lastGeometry = geometry
        report(geometry[0], geometry[1], geometry[2], geometry[3])
    }

    /**
     * Pixel bounds of the display the surface is shown on.
     *
     * WindowManager.currentWindowMetrics is the non-deprecated API (Android 11+)
     * and reports the metrics of the display a non-activity context is attached
     * to; the legacy Display path is only a fallback for older releases.
     */
    @Suppress("DEPRECATION")
    private fun displayBounds(): Point {
        val context = surface.context
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val windowManager = context.getSystemService(android.view.WindowManager::class.java)
                val bounds = windowManager?.currentWindowMetrics?.bounds
                if (bounds != null && !bounds.isEmpty) return Point(bounds.width(), bounds.height())
            }
        }
        val displaySize = Point()
        runCatching { surface.display?.getRealSize(displaySize) }
        return displaySize
    }

    override fun close() {
        closed = true
        surface.removeCallbacks(update)
        surface.removeOnLayoutChangeListener(layout)
        surface.removeOnAttachStateChangeListener(attach)
        (surface as? SurfaceView)?.holder?.removeCallback(holder)
    }
}
