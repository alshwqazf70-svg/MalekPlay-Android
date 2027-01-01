package com.malekplay.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderPlaybackErrorPolicyTest {
    @Test
    fun documentedDecodingErrorCodesAreRecognisedWithoutReadingTheName() {
        listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
        ).forEach { code ->
            assertTrue(
                "code $code must be a decoder failure",
                DecoderPlaybackErrorPolicy.isDecoderFailure(code, null, emptySequence())
            )
        }
    }

    @Test
    fun unrelatedErrorCodesAreNotDecoderFailures() {
        listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
        ).forEach { code ->
            assertFalse(
                "code $code must not be a decoder failure",
                DecoderPlaybackErrorPolicy.isDecoderFailure(code, "ERROR_CODE_UNRELATED", emptySequence())
            )
        }
    }

    @Test
    fun unknownFutureCodeFallsBackToTheNameAndTheCauseChain() {
        assertTrue(
            DecoderPlaybackErrorPolicy.isDecoderFailure(
                errorCode = 9999,
                errorCodeName = "ERROR_CODE_DECODING_SOMETHING_NEW",
                causes = emptySequence()
            )
        )
        // A cause named like Media3's decoder exception is enough on its own.
        assertTrue(
            DecoderPlaybackErrorPolicy.isDecoderFailure(
                errorCode = 9999,
                errorCodeName = null,
                causes = sequenceOf<Throwable>(
                    IllegalStateException("wrapped"),
                    DecoderInitializationMarker()
                )
            )
        )
        assertFalse(
            DecoderPlaybackErrorPolicy.isDecoderFailure(
                errorCode = 9999,
                errorCodeName = "ERROR_CODE_UNSPECIFIED",
                causes = sequenceOf<Throwable>(IllegalStateException("unrelated"))
            )
        )
    }
}

/** Named to match Media3's nested decoder-initialization failure. */
private class DecoderInitializationMarker : IllegalStateException("decoder init failed")
