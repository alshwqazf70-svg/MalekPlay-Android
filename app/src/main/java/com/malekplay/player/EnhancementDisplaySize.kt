package com.malekplay.player

internal object EnhancementDisplaySize {
    /** Visible output wins over decoder/input surfaces and the default display. */
    fun resolve(
        presentation: Pair<Int, Int>?,
        playerSurface: Pair<Int, Int>?,
        outputDisplay: Pair<Int, Int>?,
        fallback: Pair<Int, Int>?
    ): Pair<Int, Int> = sequenceOf(presentation, playerSurface, outputDisplay, fallback)
        .filterNotNull().firstNotNullOfOrNull { validSize(it.first, it.second) } ?: (0 to 0)

    /** Media3 reports zero or LENGTH_UNSET when the surface disappears. */
    fun validSize(width: Int, height: Int): Pair<Int, Int>? =
        if (width in 1..16_384 && height in 1..16_384) width to height else null
}
