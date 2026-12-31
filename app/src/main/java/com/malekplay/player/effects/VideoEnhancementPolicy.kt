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
    val downgradeReason: String? = null,
    val workloadScale: Float = 1f,
    val spatialProcessingAllowed: Boolean = true
)

/** Independent signals: source quality, display stretch, estimated compression, and GPU budget. */
data class AdaptiveVideoEnhancement(
    val validSource: Boolean = false,
    val magnification: Float = 0f,
    val resolutionBoost: Float = 0f,
    val compressionPressure: Float = 0f,
    val denoiseScale: Float = 0f,
    val detailScale: Float = 0f,
    val upscaleTarget: VideoUpscaleTarget? = null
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
    /** No resolution eligibility ceiling: even 4K+ may receive explicitly requested light processing. */
    fun adapt(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        tuning: VideoEnhancementTuning,
        bitrate: Int = -1,
        frameRate: Float = -1f
    ): AdaptiveVideoEnhancement {
        if (sourceWidth <= 0 || sourceHeight <= 0) return AdaptiveVideoEnhancement()
        val shortEdge = minOf(sourceWidth, sourceHeight).toFloat()
        val bands = listOf(144f to 1f, 240f to 0.95f, 360f to 0.85f, 480f to 0.65f,
            720f to 0.40f, 1080f to 0.18f, 1440f to 0.08f, 2160f to 0.025f, 4320f to 0f)
        val sourceDemand = when {
            shortEdge <= bands.first().first -> bands.first().second
            shortEdge >= bands.last().first -> bands.last().second
            else -> {
                val (low, high) = bands.zipWithNext().first { shortEdge <= it.second.first }
                val fraction = kotlin.math.ln(shortEdge / low.first) / kotlin.math.ln(high.first / low.first)
                low.second + fraction * (high.second - low.second)
            }
        }
        val magnification = VideoUpscaleTargetPolicy.coverage(sourceWidth, sourceHeight, displayWidth, displayHeight)
        val stretch = VideoUpscaleTargetPolicy.resolutionBoost(sourceWidth, sourceHeight, displayWidth, displayHeight)
        // Bitrate is only a proxy, never a claim to have measured decoded-frame noise.
        // Unknown metadata keeps a conservative baseline rather than assuming damaged video.
        val compression = if (bitrate > 0 && frameRate.isFinite() && frameRate in 1f..240f) {
            val bitsPerPixel = bitrate.toDouble() / (sourceWidth.toDouble() * sourceHeight * frameRate)
            ((0.16 - bitsPerPixel) / 0.12).toFloat().coerceIn(0f, 1f)
        } else 0.35f
        val budget = if (tuning.spatialProcessingAllowed) tuning.workloadScale.coerceIn(0f, 1f) else 0f
        val restoration = sourceDemand * (0.65f + 0.35f * stretch) * budget
        return AdaptiveVideoEnhancement(
            validSource = true,
            magnification = magnification,
            resolutionBoost = stretch * sourceDemand * budget,
            compressionPressure = compression,
            denoiseScale = sourceDemand * (0.60f + 0.40f * compression) * budget,
            detailScale = restoration * (1f - 0.25f * compression),
            upscaleTarget = if (budget > 0f) VideoUpscaleTargetPolicy.resolve(
                sourceWidth, sourceHeight, displayWidth, displayHeight,
                tuning.effective.upscaleMaxLongEdge, tuning.effective.upscaleMaxPixels
            ) else null
        )
    }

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

    /**
     * Preset strengths scaled for a heavily magnified source.
     *
     * The shader already scales its macro term and its edge gates with [boost],
     * but the per-preset strengths themselves are tuned for footage that is
     * roughly display-sized. A 144p clip stretched 4x needs more gain in the
     * detail stage and a gentler denoiser than the same preset applied to 1080p;
     * without this the user's preset choice produced a change too small to see.
     * At boost 0 every multiplier is exactly 1.0, so high-quality sources keep
     * the conservative tuning untouched.
     */
    fun detailStrengthFor(base: Float, boost: Float): Float =
        base * (1f + 0.30f * boost.coerceIn(0f, 1f))

    fun clarityStrengthFor(base: Float, boost: Float): Float =
        base * (1f + 0.55f * boost.coerceIn(0f, 1f))

    fun contrastBoostFor(base: Float, boost: Float): Float =
        base * (1f + 0.30f * boost.coerceIn(0f, 1f))

    fun vibranceStrengthFor(base: Float, boost: Float): Float =
        base * (1f + 0.45f * boost.coerceIn(0f, 1f))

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
        return VideoEnhancementTuning(
            requested, effective, reason,
            workloadScale = when {
                thermalStatus != null && thermalStatus >= 3 -> 0.45f
                thermalStatus != null && thermalStatus >= 2 -> 0.75f
                performanceCap != null -> 0.75f
                else -> 1f
            },
            spatialProcessingAllowed = thermalStatus == null || thermalStatus < 4
        )
    }
}

/**
 * Recovers from the dropped-frame performance ceiling.
 *
 * The ceiling is intentionally cheap to enter and expensive to leave: a single
 * burst must not flap between presets, but a cap that is never lifted leaves a
 * session stuck at ECONOMY for the rest of the item even after the GPU settled
 * (for example after a one-off thumbnail/notification hiccup). One gentle step
 * up is allowed after [recoveryWindowMs] without a new dropped-frame burst,
 * and the cap is lifted entirely one step later. Because the cap starts at the
 * last observed preset, recovery is at most two steps and always verifiable.
 */
object VideoEnhancementCapRecoveryPolicy {
    const val RECOVERY_WINDOW_MS: Long = 20_000L

    /**
     * True once a full window elapsed with no new dropped-frame burst.
     * The caller resets its timestamp after every step so recovery is spaced.
     */
    fun isDue(
        elapsedWithoutDropsMs: Long,
        recoveryWindowMs: Long = RECOVERY_WINDOW_MS
    ): Boolean = elapsedWithoutDropsMs >= recoveryWindowMs

    /** One step up from [cap]; null means the ceiling is lifted entirely. */
    fun nextCap(cap: VideoEnhancementProfile): VideoEnhancementProfile? = when (cap) {
        VideoEnhancementProfile.ECONOMY -> VideoEnhancementProfile.BALANCED
        VideoEnhancementProfile.BALANCED -> null
        VideoEnhancementProfile.ULTRA -> null
    }

    /**
     * Cap to install after one clean window. `null` cap means enhancement was
     * never throttled and stays unthrottled; otherwise [nextCap] steps it up
     * once so recovery from ECONOMY takes two spaced windows instead of one.
     */
    fun recover(cap: VideoEnhancementProfile?): VideoEnhancementProfile? =
        if (cap == null) null else nextCap(cap)
}

/** Display-sized upscaling target with a strict GPU texture budget. */
data class VideoUpscaleTarget(val longEdge: Int, val shortEdge: Int)

object VideoUpscaleTargetPolicy {

    /** Input texels per decoded source pixel, after the actual bounded Lanczos stage. */
    fun detailTexelScale(sourceWidth: Int, sourceHeight: Int, target: VideoUpscaleTarget?): Float {
        if (sourceWidth <= 0 || sourceHeight <= 0 || target == null ||
            target.longEdge <= 0 || target.shortEdge <= 0
        ) return 1f
        // Flexible-orientation Lanczos fits long/short edges with a uniform scale.
        return minOf(
            target.longEdge.toFloat() / maxOf(sourceWidth, sourceHeight),
            target.shortEdge.toFloat() / minOf(sourceWidth, sourceHeight)
        ).coerceIn(1f, 16f)
    }

    /**
     * The uniform factor the display has to stretch the frame by.
     *
     * This is the standard "fit inside the display box" scale, so it is the same
     * number for landscape content on a portrait window as for the reverse: the
     * frame is letterboxed on one axis, and the binding axis is the one that
     * limits magnification. Old code compared *long edge to long edge*, which
     * silently assumed the video and the display share an orientation; a 356x852
     * portrait clip on a 1080x2340 phone then looked "as big as the display" and
     * the whole enhancement path reported nothing to do.
     */
    fun coverage(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Float {
        if (sourceWidth <= 0 || sourceHeight <= 0 ||
            displayWidth <= 0 || displayHeight <= 0
        ) return 0f
        val horizontal = displayWidth.toFloat() / sourceWidth.toFloat()
        val vertical = displayHeight.toFloat() / sourceHeight.toFloat()
        val value = minOf(horizontal, vertical)
        return if (value.isFinite() && value > 0f) value else 0f
    }

    /**
     * The largest 1x..magnified target that covers the display on both axes
     * without breaking the source aspect ratio or the GPU budget.
     *
     * A target is produced as soon as the frame is magnified by more than
     * [MIN_MEANINGFUL_COVERAGE]; below that the resampling would cost GPU time
     * for a sub-pixel difference nobody can see.
     */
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

        val sourceLong = maxOf(sourceWidth, sourceHeight).toDouble()
        val sourceShort = minOf(sourceWidth, sourceHeight).toDouble()
        // LanczosResample applies one uniform factor, so the target keeps the
        // source aspect ratio (4:3 and ultrawide footage must not distort). The
        // display fit is the same scale [coverage] reports, then bounded by the
        // device texture budget.
        val budgetScale = minOf(
            maxLongEdge.toDouble() / sourceLong,
            kotlin.math.sqrt(maxPixels.toDouble() / (sourceLong * sourceShort))
        )
        val scale = minOf(
            coverage(sourceWidth, sourceHeight, displayWidth, displayHeight).toDouble(),
            budgetScale
        )
        if (!scale.isFinite() || scale <= MIN_MEANINGFUL_COVERAGE) return null

        var targetLong = kotlin.math.round(sourceLong * scale).toInt()
        var targetShort = kotlin.math.round(sourceShort * scale).toInt()
        // Rounding, not truncation: an exact display fit must land on the exact
        // edge (356x852 on a 2340-tall window is 2340, not 2339), otherwise the
        // resampling leaves a hairline of the letterbox. The budget is then
        // enforced arithmetically, because exceeding maxPixels is what makes the
        // texture allocation fail and the whole chain fall back to unenhanced.
        while (targetLong.toLong() * targetShort.toLong() > maxPixels.toLong()) {
            if (targetLong >= targetShort) targetLong-- else targetShort--
        }
        targetLong = targetLong.coerceIn(sourceLong.toInt() + 1, maxLongEdge)
        targetShort = targetShort.coerceAtLeast(sourceShort.toInt() + 1)
        return VideoUpscaleTarget(targetLong, targetShort)
    }

    /**
     * The smallest magnification worth a resampling pass. 1.02 keeps the
     * stage out of the way for content that already matches the display,
     * while still helping 720p material on a 1440p panel.
     */
    const val MIN_MEANINGFUL_COVERAGE = 1.02f

    /**
     * How strongly a source is magnified on this display, normalized to 0..1.
     *
     * 0 means the video is shown at (or above) native size. 1 means the frame
     * is stretched by [FULL_BOOST_COVERAGE] or more on its worst axis: the
     * regime where a 144p-360p clip has to be rebuilt from very few samples and
     * a fixed sub-pixel unsharp mask is invisible.
     *
     * The curve is logarithmic so the boost rises where it matters: the step
     * from 144p to 240p on a 1080p panel is a much bigger perceptual jump than
     * the step from 720p to 900p, and a linear curve spent its range on the
     * latter. `BOOST_MIN_COVERAGE` is the point where magnification starts to
     * be visible; below it the shader keeps its conservative native path.
     */
    fun resolutionBoost(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Float {
        val magnification = coverage(sourceWidth, sourceHeight, displayWidth, displayHeight)
        if (magnification <= BOOST_MIN_COVERAGE) return 0f
        if (magnification >= FULL_BOOST_COVERAGE) return 1f
        val low = kotlin.math.ln(BOOST_MIN_COVERAGE.toDouble())
        val high = kotlin.math.ln(FULL_BOOST_COVERAGE.toDouble())
        val ratio = (kotlin.math.ln(magnification.toDouble()) - low) / (high - low)
        return ratio.toFloat().coerceIn(0f, 1f)
    }

    /** Magnification below this is imperceptible; the shader stays conservative. */
    const val BOOST_MIN_COVERAGE = 1.15f

    /**
     * 3x is the point where the strongest reconstruction path applies. The
     * reported on-device case (356x852 portrait clip on a 1080x2340 phone) is
     * magnified 2.75x, so it lands at ~92% of the curve, 144p/240p material
     * saturates it, and a 720p source on the same panel stays near zero because
     * it is already wider than the display.
     */
    const val FULL_BOOST_COVERAGE = 3f
}
