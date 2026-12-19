package com.malekplay.player

internal object EnhancementDisplaySize {
    /** Media3 reports zero or LENGTH_UNSET when the surface disappears. */
    fun validSize(width: Int, height: Int): Pair<Int, Int>? =
        if (width in 1..16_384 && height in 1..16_384) width to height else null
}
