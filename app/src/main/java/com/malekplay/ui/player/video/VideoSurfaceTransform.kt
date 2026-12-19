package com.malekplay.ui.player.video

import android.view.View

/** The caller supplies PlayerView.videoSurfaceView; subtitle and controller siblings stay untouched. */
internal fun applyVideoSurfaceTransform(surface: View, zoom: Float, panX: Float, panY: Float) {
    val scale = zoom.takeIf { it.isFinite() }?.coerceIn(1f, PlayerZoomPolicy.MAX_SCALE) ?: 1f
    surface.scaleX = scale
    surface.scaleY = scale
    surface.translationX = PlayerZoomPolicy.clampPan(panX, surface.width, scale)
    surface.translationY = PlayerZoomPolicy.clampPan(panY, surface.height, scale)
}
