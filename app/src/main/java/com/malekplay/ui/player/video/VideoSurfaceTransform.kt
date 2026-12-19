package com.malekplay.ui.player.video

import android.view.View

/** The caller supplies PlayerView.videoSurfaceView; subtitle and controller siblings stay untouched. */
internal fun applyVideoSurfaceTransform(surface: View, zoom: Float, panX: Float, panY: Float) {
    val scale = zoom.takeIf { it.isFinite() }?.coerceIn(1f, PlayerZoomPolicy.MAX_SCALE) ?: 1f
    val x = PlayerZoomPolicy.clampPan(panX, surface.width, scale)
    val y = PlayerZoomPolicy.clampPan(panY, surface.height, scale)
    if (surface.scaleX != scale) surface.scaleX = scale
    if (surface.scaleY != scale) surface.scaleY = scale
    if (surface.translationX != x) surface.translationX = x
    if (surface.translationY != y) surface.translationY = y
}
