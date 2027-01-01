package com.malekplay.core.ui.util

import android.media.MediaCodecList
import android.os.Build
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object DecoderInfo {
    const val KEY_VIDEO_DECODER_NAME = "com.malekplay.video.decoder.name"
    const val KEY_VIDEO_DECODER_ACCELERATION = "com.malekplay.video.decoder.acceleration"
    const val KEY_VIDEO_DECODER_GENERATION = "com.malekplay.video.decoder.generation"
    const val KEY_VIDEO_DECODER_ERROR = "com.malekplay.video.decoder.error"

    enum class Acceleration { HARDWARE, SOFTWARE, UNKNOWN }
    private val accelerationCache = ConcurrentHashMap<String, Acceleration>()
    private val codecClassificationLoaded = AtomicBoolean(false)

    /** Called off the UI/player looper; codec enumeration happens at most once. */
    fun cachePlatformCodecClassifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            !codecClassificationLoaded.compareAndSet(false, true)
        ) return
        runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filterNot { it.isEncoder }
                .forEach { info ->
                    accelerationCache[info.name.lowercase(Locale.ROOT)] = when {
                        info.isHardwareAccelerated -> Acceleration.HARDWARE
                        info.isSoftwareOnly -> Acceleration.SOFTWARE
                        else -> Acceleration.UNKNOWN
                    }
                }
        }.onFailure { codecClassificationLoaded.set(false) }
    }

    /** Classifies the decoder Media3 actually initialized, not device capability. */
    fun accelerationForDecoderName(name: String?): Acceleration {
        if (name.isNullOrBlank()) return Acceleration.UNKNOWN
        val cacheKey = name.lowercase(Locale.ROOT)
        accelerationCache[cacheKey]?.let { return it }
        return DecoderClassificationPolicy.classify(name, Build.VERSION.SDK_INT)
            .also { accelerationCache.putIfAbsent(cacheKey, it) }
    }

    /** Shortens "video/avc" to "AVC" for the info panel. */
    fun shortCodec(mimeType: String?): String {
        if (mimeType.isNullOrBlank()) return "—"
        return when {
            mimeType.contains("avc", true) || mimeType.contains("h264", true) -> "H.264"
            mimeType.contains("hevc", true) || mimeType.contains("h265", true) -> "HEVC"
            mimeType.contains("av01", true) -> "AV1"
            mimeType.contains("vp9", true) -> "VP9"
            mimeType.contains("vp8", true) -> "VP8"
            mimeType.contains("mp4a", true) -> "AAC"
            mimeType.contains("opus", true) -> "Opus"
            mimeType.contains("vorbis", true) -> "Vorbis"
            mimeType.contains("flac", true) -> "FLAC"
            // Media3 reports MP3 as "audio/mpeg", which contains neither "mp3"
            // nor "mp4"; only the audio MIME may be labelled MP3, because
            // "video/mpeg" is MPEG-1/2 video.
            mimeType.contains("mp3", true) -> "MP3"
            mimeType.contains("audio/", true) && mimeType.contains("mpeg", true) -> "MP3"
            // E-AC-3 must be tested first: "audio/eac3" also contains "ac3",
            // and the AC-3 branch would otherwise swallow every E-AC-3 stream.
            mimeType.contains("eac3", true) -> "E-AC-3"
            mimeType.contains("ac3", true) -> "AC-3"
            else -> mimeType.substringAfterLast('/').uppercase()
        }
    }
}

/** Codec-name fallback for API 23–28, where MediaCodecInfo has no HW/SW flag. */
internal object DecoderClassificationPolicy {
    fun classify(
        name: String?,
        sdkInt: Int,
        platformAcceleration: DecoderInfo.Acceleration? = null
    ): DecoderInfo.Acceleration {
        if (name.isNullOrBlank()) return DecoderInfo.Acceleration.UNKNOWN
        if (sdkInt >= 29) return platformAcceleration ?: DecoderInfo.Acceleration.UNKNOWN
        val normalized = name.lowercase(Locale.ROOT)
        return when {
            normalized.startsWith("omx.google.") || normalized.startsWith("c2.android.") ||
                normalized.startsWith("c2.google.") || normalized.contains("software") ||
                normalized.contains(".sw.") -> DecoderInfo.Acceleration.SOFTWARE
            listOf(
                "omx.qcom.", "omx.mtk.", "omx.sec.", "omx.exynos.", "omx.nvidia.",
                "omx.intel.", "omx.rk.", "c2.qti.", "c2.mtk.", "c2.exynos.", "c2.rk."
            ).any(normalized::startsWith) || normalized.contains(".hw.") -> DecoderInfo.Acceleration.HARDWARE
            else -> DecoderInfo.Acceleration.UNKNOWN
        }
    }
}
