package com.malekplay.player.effects

/**
 * User-facing quality preset. Presets tune GPU work; they never change decoder
 * resolution or claim to reconstruct detail that is absent from the source.
 */
enum class VideoEnhancementProfile(
    val wireValue: String,
    val denoiseStrength: Float,
    val detailStrength: Float,
    val contrastBoost: Float,
    val clarityStrength: Float,
    /** Long-edge GPU texture ceiling used only when Lanczos upscaling is requested. */
    val upscaleMaxLongEdge: Int,
    /** Maximum intermediate texture area, limiting GPU memory and fragment workload. */
    val upscaleMaxPixels: Int,
    /** Frame interpolation remains disabled for every preset; no synthetic frames are generated. */
    val previousFrameWeight: Float = 0f,
    /** Gentle skin-protected color vibrance boost for SDR/compressed footage. */
    val vibranceStrength: Float = 0f
) {
    // Presets have deliberately separated spatial-detail strengths while keeping
    // denoise and texture budgets conservative on mobile GPUs. Strengths were
    // raised for 2.1.x after on-device diagnostics showed near-invisible output
    // on compressed low-resolution sources; edge gating in the shaders bounds
    // halos, so the stronger unsharp mask stays safe.
    ECONOMY("economy", 0.22f, 0.72f, 0.10f, 0.12f, 1920, 1_500_000, vibranceStrength = 0.04f),
    BALANCED("balanced", 0.34f, 1.00f, 0.16f, 0.23f, 2560, 2_500_000, vibranceStrength = 0.08f),
    ULTRA("ultra", 0.44f, 1.18f, 0.20f, 0.30f, 2960, 3_500_000, vibranceStrength = 0.12f);

    companion object {
        fun fromWireValue(value: String?): VideoEnhancementProfile =
            entries.firstOrNull { it.wireValue == value } ?: BALANCED
    }
}

data class VideoEnhancementTuning(
    val requested: VideoEnhancementProfile,
    val effective: VideoEnhancementProfile,
    val downgradeReason: String? = null
)

/** Ordered GPU processing stages; denoise must see source pixels before resampling. */
enum class VideoEnhancementStage {
    DENOISE,
    UPSCALE,
    DETAIL
}

/**
 * Pure capability policy so legacy-device and thermal decisions are unit-testable.
 * thermalStatus uses Android PowerManager values (NONE=0, LIGHT=1, MODERATE=2,
 * SEVERE=3, CRITICAL=4, EMERGENCY=5, SHUTDOWN=6).
 */
object VideoEnhancementPolicy {
    /** Source-space denoise, optional resampling, then output-space detail enhancement. */
    fun processingOrder(includeUpscale: Boolean): List<VideoEnhancementStage> = buildList {
        add(VideoEnhancementStage.DENOISE)
        if (includeUpscale) add(VideoEnhancementStage.UPSCALE)
        add(VideoEnhancementStage.DETAIL)
    }

    /**
     * A pre-track enhancement request is safe to acknowledge only after the GPU
     * effect exists and the same player has an operational effect registry.
     */
    fun canAcceptPendingEnhancementRequest(
        pipelineCreated: Boolean,
        pipelineAttached: Boolean,
        registryOperational: Boolean
    ): Boolean = pipelineCreated && pipelineAttached && registryOperational

    fun resolve(
        requested: VideoEnhancementProfile,
        sdkInt: Int,
        isLowRamDevice: Boolean,
        memoryClassMb: Int,
        thermalStatus: Int? = null,
        performanceCap: VideoEnhancementProfile? = null
    ): VideoEnhancementTuning {
        var effective = requested
        var reason: String? = null

        val economyOnly = sdkInt < 26 || isLowRamDevice || memoryClassMb < 256
        if (economyOnly && effective != VideoEnhancementProfile.ECONOMY) {
            effective = VideoEnhancementProfile.ECONOMY
            reason = when {
                sdkInt < 26 -> "legacy_android"
                isLowRamDevice -> "low_ram_device"
                else -> "limited_memory"
            }
        }

        // Moderate heat caps Ultra at Balanced; severe heat caps all profiles at Economy.
        if (thermalStatus != null && thermalStatus >= 3 &&
            effective != VideoEnhancementProfile.ECONOMY
        ) {
            effective = VideoEnhancementProfile.ECONOMY
            reason = "thermal_severe"
        } else if (thermalStatus != null && thermalStatus >= 2 &&
            effective == VideoEnhancementProfile.ULTRA
        ) {
            effective = VideoEnhancementProfile.BALANCED
            reason = "thermal_moderate"
        }

        // A burst of dropped frames imposes a temporary ceiling for this playback item.
        if (performanceCap != null && performanceCap.ordinal < effective.ordinal) {
            effective = performanceCap
            reason = "dropped_frames"
        }
        return VideoEnhancementTuning(requested, effective, reason)
    }
}

/** Display-sized upscaling target with a strict GPU texture budget. */
data class VideoUpscaleTarget(val longEdge: Int, val shortEdge: Int)

object VideoUpscaleTargetPolicy {
    fun resolve(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        maxLongEdge: Int,
        maxPixels: Int = 4_194_304
    ): VideoUpscaleTarget? {
        if (sourceWidth <= 0 || sourceHeight <= 0 ||
            displayWidth <= 0 || displayHeight <= 0 || maxLongEdge <= 0 || maxPixels <= 0
        ) return null

        // Treat the display as a bounding box, not as the video's aspect ratio.
        // LanczosResample applies one uniform scale factor, so both target dimensions
        // must preserve the source aspect ratio or 4:3/ultrawide footage will distort.
        val displayLong = maxOf(displayWidth, displayHeight).toDouble()
        val displayShort = minOf(displayWidth, displayHeight).toDouble()
        val sourceLong = maxOf(sourceWidth, sourceHeight).toDouble()
        val sourceShort = minOf(sourceWidth, sourceHeight).toDouble()
        val scale = minOf(
            displayLong / sourceLong,
            displayShort / sourceShort,
            maxLongEdge.toDouble() / sourceLong,
            kotlin.math.sqrt(maxPixels.toDouble() / (sourceWidth.toDouble() * sourceHeight.toDouble()))
        )
        if (!scale.isFinite() || scale <= 1.0) return null

        val targetLong = (sourceLong * scale).toInt().coerceAtLeast(1)
        val targetShort = (sourceShort * scale).toInt().coerceAtLeast(1)
        if (targetLong <= sourceLong || targetShort <= sourceShort) return null
        return VideoUpscaleTarget(targetLong, targetShort)
    }

    /**
     * How strongly a source is magnified on this display, normalized to 0..1.
     *
     * 0 means the video is shown at (or above) native size, where a fixed-strength
     * unsharp mask is already sufficient. 1 means every decoded sample covers at
     * least 2.35 display pixels, the regime where compressed low-resolution clips
     * visibly benefit from additional macro-contrast recovery. The shader uses the
     * value to scale its wide-radius detail term, so high-quality sources are not
     * over-sharpened just because enhancement is enabled.
     */
    fun resolutionBoost(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Float {
        if (sourceWidth <= 0 || sourceHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) return 0f
        val sourceLong = maxOf(sourceWidth, sourceHeight).toFloat()
        val displayLong = maxOf(displayWidth, displayHeight).toFloat()
        return ((displayLong / sourceLong) - 1f).div(1.35f).coerceIn(0f, 1f)
    }
}
