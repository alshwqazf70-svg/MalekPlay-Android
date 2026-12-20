package com.malekplay.player.effects

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Capability discovery only. This test does NOT claim that a codec can decode
 * successfully; real playback is proven separately by
 * VideoEnhancementExoPlayerMediaCodecInstrumentedTest.
 *
 * Every unsupported codec/resolution/FPS combination is emitted as SKIPPED
 * with a concrete capability reason so emulator and physical-device reports
 * can be compared without confusing advertised support with successful decode.
 */
@RunWith(AndroidJUnit4::class)
class VideoCodecCapabilityMatrixInstrumentedTest {

    @Test
    fun reportsDecoderCapabilitiesForAllTargetCodecsResolutionsAndFrameRates() {
        val targets = listOf(
            Triple("144p", 256, 144),
            Triple("240p", 426, 240),
            Triple("360p", 640, 360),
            Triple("480p", 854, 480),
            Triple("720p", 1280, 720),
            Triple("1080p", 1920, 1080),
            Triple("1440p", 2560, 1440),
            Triple("2160p", 3840, 2160)
        )
        val frameRates = listOf(15, 24, 30, 60)
        val mimeTypes = listOf(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            MediaFormat.MIMETYPE_VIDEO_HEVC,
            "video/x-vnd.on2.vp9",
            "video/av01"
        )
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val environment = "${Build.MANUFACTURER}/${Build.MODEL}"

        Log.i(TAG, "CAPABILITY_MATRIX_BEGIN environment=$environment api=${Build.VERSION.SDK_INT}")

        for (mime in mimeTypes) {
            val decoders = codecs.filter { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            if (decoders.isEmpty()) {
                Log.i(
                    TAG,
                    "SKIPPED mime=$mime reason=no_regular_decoder_advertised environment=$environment api=${Build.VERSION.SDK_INT}"
                )
                continue
            }

            for (decoder in decoders) {
                val capabilities = runCatching { decoder.getCapabilitiesForType(mime) }.getOrNull()
                if (capabilities == null) {
                    Log.i(TAG, "SKIPPED mime=$mime decoder=${decoder.name} reason=capabilities_unavailable")
                    continue
                }

                val video = capabilities.videoCapabilities
                val decoderType = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && decoder.isHardwareAccelerated -> "Hardware"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && decoder.isSoftwareOnly -> "Software"
                    else -> "Unknown"
                }
                val profiles = capabilities.profileLevels.joinToString(",") {
                    "profile:${it.profile}-level:${it.level}"
                }.ifBlank { "not_reported" }
                val colors = capabilities.colorFormats.joinToString(",")
                val adaptive = runCatching {
                    capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)
                }.getOrDefault(false)
                val secure = runCatching {
                    capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                }.getOrDefault(false)
                val maxInstances = runCatching { capabilities.maxSupportedInstances }.getOrNull() ?: -1

                Log.i(
                    TAG,
                    "DECODER mime=$mime name=${decoder.name} type=$decoderType " +
                        "profiles=$profiles colors=$colors adaptive=$adaptive secure=$secure " +
                        "maxInstances=$maxInstances " +
                        "widths=${video?.supportedWidths ?: "unknown"} " +
                        "heights=${video?.supportedHeights ?: "unknown"} " +
                        "fps=${video?.supportedFrameRates ?: "unknown"}"
                )

                for ((label, width, height) in targets) {
                    for (fps in frameRates) {
                        val supported = runCatching {
                            video?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
                        }.getOrDefault(false)
                        val status = if (supported) "CAPABLE_NOT_DECODE_PROVEN" else "SKIPPED"
                        val reason = if (supported) {
                            "advertised_by_CodecCapabilities_real_playback_not_proven_here"
                        } else {
                            "size_or_frame_rate_not_advertised"
                        }
                        Log.i(
                            TAG,
                            "MATRIX status=$status mime=$mime resolution=$label actual=${width}x${height} " +
                                "fps=$fps decoder=${decoder.name} type=$decoderType reason=$reason"
                        )
                    }
                }
            }
        }
        Log.i(TAG, "CAPABILITY_MATRIX_END environment=$environment api=${Build.VERSION.SDK_INT}")
    }

    private companion object {
        const val TAG = "MalekPlayCodecMatrix"
    }
}
