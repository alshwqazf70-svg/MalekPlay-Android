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
                    accelerationCache[info.name] = when {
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
        accelerationCache[name]?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return Acceleration.UNKNOWN
        val normalized = name.lowercase(Locale.ROOT)
        return when {
            normalized.startsWith("omx.google.") || normalized.startsWith("c2.android.") ||
                normalized.startsWith("c2.google.") || normalized.contains("software") -> Acceleration.SOFTWARE
            normalized.startsWith("omx.") || normalized.startsWith("c2.") -> Acceleration.HARDWARE
            else -> Acceleration.UNKNOWN
        }.also { accelerationCache.putIfAbsent(name, it) }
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
            mimeType.contains("mp3", true) -> "MP3"
            mimeType.contains("ac3", true) -> "AC-3"
            mimeType.contains("eac3", true) -> "E-AC-3"
            else -> mimeType.substringAfterLast('/').uppercase()
        }
    }
}
