package com.malekplay.player

import androidx.media3.common.PlaybackException

/**
 * Classifies playback errors that point at the video decoder.
 *
 * The numeric [PlaybackException] error codes are part of the public Media3 API,
 * while the code name is derived from a switch table that has been renamed in
 * the past. Matching the codes keeps decoder-failure recovery working across
 * Media3 upgrades; the name check is kept only as a defensive fallback for a
 * future code outside the documented set.
 */
internal object DecoderPlaybackErrorPolicy {
    private val decoderCodes = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
    )

    fun isDecoderFailure(
        errorCode: Int,
        errorCodeName: String?,
        causes: Sequence<Throwable>
    ): Boolean {
        if (errorCode in decoderCodes) return true
        if (errorCodeName?.contains("DECODER", ignoreCase = true) == true ||
            errorCodeName?.contains("DECODING", ignoreCase = true) == true
        ) return true
        // MediaCodec.CodecException and the decoder exceptions Media3 wraps are
        // platform classes, so their identities are stable across versions.
        return causes.any { cause ->
            cause.javaClass.simpleName.contains("DecoderInitialization") ||
                cause.javaClass.simpleName.contains("DecoderFailed") ||
                cause.javaClass.name == "android.media.MediaCodec" + "$" + "CodecException"
        }
    }
}
