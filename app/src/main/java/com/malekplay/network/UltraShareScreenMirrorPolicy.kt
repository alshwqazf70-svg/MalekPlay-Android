package com.malekplay.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Android API 23..36 compatibility policy for Group Screen Mirroring.
 *
 * Keeps minSdk = 23 (Android 6.0) and targetSdk = 36 (Android 16) intact while
 * gating platform features explicitly by SDK level.
 */
object UltraShareScreenMirrorPolicy {
    // Keep the media stream listener separate from Mesh direct-control MPC2 (38746).
    const val DEFAULT_STREAM_PORT = 38_747
    const val MAX_MIRROR_VIEWERS = 8
    const val DEFAULT_MAX_WIDTH = 1280
    const val DEFAULT_MAX_HEIGHT = 720
    const val DEFAULT_FPS = 30
    const val DEFAULT_BITRATE_BPS = 2_500_000
    const val LOW_MEMORY_MAX_WIDTH = 960
    const val LOW_MEMORY_MAX_HEIGHT = 540
    const val LOW_MEMORY_FPS = 24
    const val LOW_MEMORY_BITRATE_BPS = 1_500_000

    enum class MirrorQualityMode { AUTO, MANUAL }

    enum class MirrorQualityPreset(
        val maxLongEdge: Int,
        val maxShortEdge: Int,
        val fps: Int,
        val bitrateBps: Int
    ) {
        LOW(640, 360, 15, 600_000),
        MEDIUM(854, 480, 20, 1_000_000),
        HIGH(1280, 720, 30, 2_500_000),
        ULTRA(1920, 1080, 30, 5_000_000)
    }

    /**
     * Decoder limits reported by a viewer over the authenticated room control channel.
     * Unknown/legacy viewers intentionally use a conservative Android 6-safe ceiling.
     */
    data class ViewerVideoCapabilities(
        val maxLongEdge: Int,
        val maxShortEdge: Int,
        val maxFps: Int,
        val maxBitrateBps: Int
    ) {
        init {
            require(maxLongEdge in 320..4096)
            require(maxShortEdge in 240..4096)
            require(maxFps in 1..120)
            require(maxBitrateBps in 100_000..50_000_000)
        }

        companion object {
            val CONSERVATIVE_UNKNOWN = ViewerVideoCapabilities(
                maxLongEdge = 640,
                maxShortEdge = 360,
                maxFps = 15,
                maxBitrateBps = 600_000
            )
        }
    }

    data class CaptureProfile(
        val maxWidth: Int,
        val maxHeight: Int,
        val fps: Int,
        val bitrateBps: Int,
        val iFrameIntervalSec: Int = 1,
        val maxViewers: Int = MAX_MIRROR_VIEWERS
    )

    /** Screen capture is restricted to the authenticated and fully synchronized room authority. */
    fun canStartScreenMirroring(isRoomAuthority: Boolean, isRoomReady: Boolean): Boolean =
        isRoomAuthority && isRoomReady

    /** Returns a user-visible reason when screen mirroring is not currently permitted. */
    fun screenMirrorStartBlockedReason(
        isRoomAuthority: Boolean,
        isRoomReady: Boolean
    ): String? = when {
        !isRoomAuthority ->
            "مشاركة الشاشة متاحة لمنشئ المجموعة فقط؛ الجهاز المنضم يشاهد البث ولا يلتقط شاشته."
        !isRoomReady ->
            "جارٍ تجهيز غرفة Mesh الآمنة؛ انتظر اكتمال اتصال الأجهزة قبل بدء مشاركة الشاشة."
        else -> null
    }

    /** Keep the temporary room alive while either side is actively mirroring. */
    fun shouldKeepRoomAliveForMirroring(
        hostActive: Boolean,
        hostStarting: Boolean,
        viewerHasIncomingOffer: Boolean
    ): Boolean = hostActive || hostStarting || viewerHasIncomingOffer

    fun supportsMediaProjection(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.LOLLIPOP

    /**
     * Android 14+ (API 34+) requires registering a MediaProjection.Callback before
     * createVirtualDisplay() and using FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION.
     */
    fun requiresMediaProjectionCallback(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    fun requiresTypedMediaProjectionForegroundService(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.Q

    fun mediaProjectionForegroundServiceType(sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }

    enum class MirrorAudioMode(val wire: Int) {
        NONE(0),
        INTERNAL_AUDIO(1),
        MICROPHONE(2);

        companion object {
            fun fromWire(wire: Int, audioEnabledFallback: Boolean): MirrorAudioMode =
                entries.firstOrNull { it.wire == wire }
                    ?: if (audioEnabledFallback) INTERNAL_AUDIO else NONE
        }
    }

    /** AudioPlaybackCapture API was introduced in Android 10 (API 29). */
    fun supportsSystemAudioCapture(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.Q

    fun supportsAudioPlaybackCapture(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        supportsSystemAudioCapture(sdkInt)

    /** Microphone capture via AudioRecord is supported across API 23..36 (Android 6–16). */
    fun supportsMicrophoneCapture(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.M

    fun availableAudioModes(sdkInt: Int = Build.VERSION.SDK_INT): List<MirrorAudioMode> =
        if (supportsAudioPlaybackCapture(sdkInt)) {
            listOf(MirrorAudioMode.NONE, MirrorAudioMode.INTERNAL_AUDIO, MirrorAudioMode.MICROPHONE)
        } else {
            listOf(MirrorAudioMode.NONE, MirrorAudioMode.MICROPHONE)
        }

    fun requiresRecordAudioPermission(mode: MirrorAudioMode): Boolean =
        mode != MirrorAudioMode.NONE

    fun hasRecordAudioPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Resolves a single mutually-exclusive audio capture source.
     * Never falls back from INTERNAL_AUDIO to MICROPHONE automatically (so the app
     * never pretends microphone audio is internal device audio) and never starts
     * both audio sources simultaneously.
     */
    fun resolveEffectiveAudioMode(
        requested: MirrorAudioMode,
        hasRecordAudioPermission: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): MirrorAudioMode = when (requested) {
        MirrorAudioMode.NONE -> MirrorAudioMode.NONE
        MirrorAudioMode.INTERNAL_AUDIO -> {
            if (supportsAudioPlaybackCapture(sdkInt) && hasRecordAudioPermission) {
                MirrorAudioMode.INTERNAL_AUDIO
            } else {
                MirrorAudioMode.NONE
            }
        }
        MirrorAudioMode.MICROPHONE -> {
            if (supportsMicrophoneCapture(sdkInt) && hasRecordAudioPermission) {
                MirrorAudioMode.MICROPHONE
            } else {
                MirrorAudioMode.NONE
            }
        }
    }

    fun hasAudioCapturePermission(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (!supportsSystemAudioCapture(sdkInt)) return false
        return hasRecordAudioPermission(context)
    }

    fun selectCaptureProfile(memoryClassMb: Int, activeViewers: Int = 1): CaptureProfile {
        val safeMem = memoryClassMb.coerceAtLeast(64)
        val safeViewers = activeViewers.coerceAtLeast(1)
        return when {
            safeMem < 192 -> CaptureProfile(
                maxWidth = LOW_MEMORY_MAX_WIDTH,
                maxHeight = LOW_MEMORY_MAX_HEIGHT,
                fps = LOW_MEMORY_FPS,
                bitrateBps = LOW_MEMORY_BITRATE_BPS,
                maxViewers = 4
            )
            safeViewers >= 4 -> CaptureProfile(
                maxWidth = DEFAULT_MAX_WIDTH,
                maxHeight = DEFAULT_MAX_HEIGHT,
                fps = 24,
                bitrateBps = 2_000_000,
                maxViewers = MAX_MIRROR_VIEWERS
            )
            else -> CaptureProfile(
                maxWidth = DEFAULT_MAX_WIDTH,
                maxHeight = DEFAULT_MAX_HEIGHT,
                fps = DEFAULT_FPS,
                bitrateBps = DEFAULT_BITRATE_BPS,
                maxViewers = MAX_MIRROR_VIEWERS
            )
        }
    }

    /**
     * Resolves one encoder ceiling for the whole room. AUTO deliberately starts at
     * the conservative baseline; MANUAL raises quality only when every known viewer
     * advertises support. Missing capabilities never imply a powerful decoder.
     */
    fun resolveCaptureProfile(
        mode: MirrorQualityMode,
        preset: MirrorQualityPreset = MirrorQualityPreset.HIGH,
        viewerCapabilities: List<ViewerVideoCapabilities> = emptyList(),
        activeViewers: Int = 1
    ): CaptureProfile {
        val requested = if (mode == MirrorQualityMode.AUTO) {
            ViewerVideoCapabilities.CONSERVATIVE_UNKNOWN
        } else {
            ViewerVideoCapabilities(
                maxLongEdge = preset.maxLongEdge,
                maxShortEdge = preset.maxShortEdge,
                maxFps = preset.fps,
                maxBitrateBps = preset.bitrateBps
            )
        }
        val limits = (viewerCapabilities.ifEmpty {
            listOf(ViewerVideoCapabilities.CONSERVATIVE_UNKNOWN)
        }).fold(requested) { current, viewer ->
            ViewerVideoCapabilities(
                maxLongEdge = minOf(current.maxLongEdge, viewer.maxLongEdge),
                maxShortEdge = minOf(current.maxShortEdge, viewer.maxShortEdge),
                maxFps = minOf(current.maxFps, viewer.maxFps),
                maxBitrateBps = minOf(current.maxBitrateBps, viewer.maxBitrateBps)
            )
        }
        return CaptureProfile(
            maxWidth = limits.maxLongEdge,
            maxHeight = limits.maxShortEdge,
            fps = limits.maxFps,
            bitrateBps = limits.maxBitrateBps,
            maxViewers = MAX_MIRROR_VIEWERS
        )
    }

    /**
     * Scales source screen dimensions down to fit inside [maxWidth] x [maxHeight]
     * while preserving aspect ratio and rounding to encoder alignment (typically 16).
     */
    fun computeAlignedVideoSize(
        sourceWidth: Int,
        sourceHeight: Int,
        maxLongEdge: Int,
        maxShortEdge: Int,
        widthAlignment: Int = 16,
        heightAlignment: Int = 16
    ): Pair<Int, Int> {
        require(sourceWidth > 0 && sourceHeight > 0) { "Source display dimensions must be positive." }
        val alignW = widthAlignment.coerceAtLeast(2)
        val alignH = heightAlignment.coerceAtLeast(2)
        val isLandscape = sourceWidth >= sourceHeight
        val targetMaxW = if (isLandscape) maxLongEdge else maxShortEdge
        val targetMaxH = if (isLandscape) maxShortEdge else maxLongEdge
        val scale = minOf(
            1.0,
            targetMaxW.toDouble() / sourceWidth.toDouble(),
            targetMaxH.toDouble() / sourceHeight.toDouble()
        )
        val rawW = (sourceWidth * scale).toInt().coerceAtLeast(alignW * 8)
        val rawH = (sourceHeight * scale).toInt().coerceAtLeast(alignH * 8)
        val alignedW = ((rawW / alignW) * alignW).coerceAtLeast(alignW * 8)
        val alignedH = ((rawH / alignH) * alignH).coerceAtLeast(alignH * 8)
        return alignedW to alignedH
    }
}
