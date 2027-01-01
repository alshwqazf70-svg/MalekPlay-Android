package com.malekplay.ui.player.video

/**
 * Describes HDR metadata without processing video frames or changing the decoder.
 * Display HDR type values follow android.view.Display.HdrCapabilities.
 */
internal object HdrInfoPolicy {
    /**
     * HDR formats the display advertises, empty when it advertises none.
     *
     * Returns labels instead of a finished sentence so the caller can localize
     * both the list separator and the "none" message.
     */
    fun displayCapabilities(types: IntArray?): List<String> =
        types?.toList().orEmpty().mapNotNull { type ->
            when (type) {
                1 -> "Dolby Vision"
                2 -> "HDR10"
                3 -> "HLG"
                4 -> "HDR10+"
                else -> null
            }
        }.distinct()

    /** True for a codec string whose transfer is Dolby Vision, checked before the transfer. */
    fun isDolbyVision(codecs: String?): Boolean {
        val codec = codecs.orEmpty().lowercase()
        return codec.contains("dvhe") || codec.contains("dvh1") ||
            codec.contains("dvav") || codec.contains("dva1")
    }

    /** Transfer-characteristic bucket of the stream; the caller localizes it. */
    fun streamTransferKind(codecs: String?, colorTransfer: Int?): Kind = when {
        isDolbyVision(codecs) -> Kind.DOLBY_VISION
        colorTransfer == 6 -> Kind.HDR10_PQ
        colorTransfer == 7 -> Kind.HLG
        else -> Kind.SDR_UNKNOWN
    }

    enum class Kind { DOLBY_VISION, HDR10_PQ, HLG, SDR_UNKNOWN }
}
