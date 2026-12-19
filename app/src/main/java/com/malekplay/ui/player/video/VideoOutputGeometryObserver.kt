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
        val displaySize = Point()
        @Suppress("DEPRECATION")
        runCatching { surface.display?.getRealSize(displaySize) }
        val geometry = listOf(
            if (available) surface.width else 0, if (available) surface.height else 0,
            displaySize.x, displaySize.y
        )
        if (geometry == lastGeometry) return
        lastGeometry = geometry
        report(geometry[0], geometry[1], geometry[2], geometry[3])
    }

    override fun close() {
        closed = true
        surface.removeCallbacks(update)
        surface.removeOnLayoutChangeListener(layout)
        surface.removeOnAttachStateChangeListener(attach)
        (surface as? SurfaceView)?.holder?.removeCallback(holder)
    }
}
