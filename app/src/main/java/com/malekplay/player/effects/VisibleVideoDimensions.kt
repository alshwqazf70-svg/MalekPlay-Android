package com.malekplay.player.effects

import kotlin.math.roundToInt

/** Use Media3 VideoSize (already cropped) first; coded Format dimensions are only a fallback. */
internal object VisibleVideoDimensions {
    fun resolve(width: Int, height: Int, rotationDegrees: Int = 0, pixelRatio: Float = 1f): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || !pixelRatio.isFinite() || pixelRatio <= 0f) return null
        val visibleWidth = width.toDouble() * pixelRatio
        if (visibleWidth < 1 || visibleWidth > Int.MAX_VALUE) return null
        val size = visibleWidth.roundToInt() to height
        return when ((rotationDegrees % 360 + 360) % 360) {
            0, 180 -> size
            90, 270 -> size.second to size.first
            else -> null
        }
    }
}
