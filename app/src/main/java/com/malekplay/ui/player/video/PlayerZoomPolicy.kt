package com.malekplay.ui.player.video

/**
 * Small, allocation-free policy for pinch zoom. Only the video surface performs
 * the scaling; this helper only bounds user input and never processes frames.
 */
internal object PlayerZoomPolicy {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 3f

    fun clampPan(pan: Float, surfaceSize: Int, scale: Float): Float {
        if (!pan.isFinite() || !scale.isFinite() || surfaceSize <= 0 || scale <= MIN_SCALE) return 0f
        val limit = surfaceSize * (scale.coerceAtMost(MAX_SCALE) - 1f) * 0.5f
        return pan.coerceIn(-limit, limit)
    }

    fun scaleBy(currentScale: Float, scaleFactor: Float): Float {
        if (!currentScale.isFinite() || !scaleFactor.isFinite() || scaleFactor <= 0f) {
            return currentScale.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: MIN_SCALE
        }
        return (currentScale.coerceIn(MIN_SCALE, MAX_SCALE) * scaleFactor)
            .coerceIn(MIN_SCALE, MAX_SCALE)
    }
}
