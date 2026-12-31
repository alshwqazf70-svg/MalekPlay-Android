package com.malekplay.player.effects

import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class VideoEnhancementPolicyTest {
    @Test fun pendingEnhancementRequiresCreatedAttachedAndOperationalGpuGraph() {
        assertTrue(
            VideoEnhancementPolicy.canAcceptPendingEnhancementRequest(
                pipelineCreated = true,
                pipelineAttached = true,
                registryOperational = true
            )
        )
        assertFalse(
            VideoEnhancementPolicy.canAcceptPendingEnhancementRequest(
                pipelineCreated = false,
                pipelineAttached = true,
                registryOperational = true
            )
        )
        assertFalse(
            VideoEnhancementPolicy.canAcceptPendingEnhancementRequest(
                pipelineCreated = true,
                pipelineAttached = false,
                registryOperational = true
            )
        )
        assertFalse(
            VideoEnhancementPolicy.canAcceptPendingEnhancementRequest(
                pipelineCreated = true,
                pipelineAttached = true,
                registryOperational = false
            )
        )
    }

    @Test fun legacyAndroidIsCappedAtEconomy() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 23, false, 512
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
        assertEquals("legacy_android", result.downgradeReason)
    }

    @Test fun lowRamDeviceIsCappedAtEconomy() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED, 30, true, 512
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
    }

    @Test fun moderateThermalStateCapsUltraAtBalanced() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 35, false, 512, 2
        )
        assertEquals(VideoEnhancementProfile.BALANCED, result.effective)
        assertEquals("thermal_moderate", result.downgradeReason)
    }

    @Test fun androidSevereThermalStatusThreeCapsBalancedAtEconomy() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED, 35, false, 512, thermalStatus = 3
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
        assertEquals("thermal_severe", result.downgradeReason)
    }

    @Test fun androidCriticalAndEmergencyThermalStatusesRemainEconomy() {
        listOf(4, 5, 6).forEach { status ->
            val result = VideoEnhancementPolicy.resolve(
                VideoEnhancementProfile.ULTRA, 35, false, 512, thermalStatus = status
            )
            assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
            assertEquals("thermal_severe", result.downgradeReason)
        }
    }

    @Test fun severeThermalStateUsesEconomy() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 35, false, 512, 4
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
    }

    @Test fun capableCoolDeviceKeepsRequestedProfile() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 35, false, 512, 0
        )
        assertEquals(VideoEnhancementProfile.ULTRA, result.effective)
        assertEquals(null, result.downgradeReason)
    }

    @Test fun android10CapableDeviceKeepsBalancedEnhancementProfile() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED,
            sdkInt = 29,
            isLowRamDevice = false,
            memoryClassMb = 512,
            thermalStatus = 0
        )
        assertEquals(VideoEnhancementProfile.BALANCED, result.effective)
        assertEquals(null, result.downgradeReason)
    }

    @Test fun enhancementProfilesUseVisibleFilterStrengthWithoutEnablingFakeInterpolation() {
        assertEquals(0f, VideoEnhancementProfile.ECONOMY.previousFrameWeight)
        assertEquals(0f, VideoEnhancementProfile.BALANCED.previousFrameWeight)
        assertEquals(0f, VideoEnhancementProfile.ULTRA.previousFrameWeight)
        assertEquals(true, VideoEnhancementProfile.BALANCED.denoiseStrength > 0.30f)
        // 1.00 keeps the 1-texel mask below the 1.20 safety cap while the shader
        // adds the resolution-scaled macro-contrast term on magnified sources.
        assertEquals(true, VideoEnhancementProfile.BALANCED.detailStrength >= 1.00f)
        assertEquals(true, VideoEnhancementProfile.ECONOMY.contrastBoost > 0f)
        assertEquals(true, VideoEnhancementProfile.BALANCED.clarityStrength > VideoEnhancementProfile.ECONOMY.clarityStrength)
        assertEquals(true, VideoEnhancementProfile.ULTRA.contrastBoost > VideoEnhancementProfile.BALANCED.contrastBoost)
    }

    @Test fun economyBalancedAndUltraHaveDistinctIncreasingDetailProfiles() {
        val economy = VideoEnhancementProfile.ECONOMY
        val balanced = VideoEnhancementProfile.BALANCED
        val ultra = VideoEnhancementProfile.ULTRA

        assertTrue(economy.detailStrength < balanced.detailStrength)
        assertTrue(balanced.detailStrength < ultra.detailStrength)
        assertTrue(economy.clarityStrength < balanced.clarityStrength)
        assertTrue(balanced.clarityStrength < ultra.clarityStrength)
        assertTrue(economy.contrastBoost < balanced.contrastBoost)
        assertTrue(balanced.contrastBoost < ultra.contrastBoost)
        assertTrue(economy.denoiseStrength < balanced.denoiseStrength)
        assertTrue(balanced.denoiseStrength < ultra.denoiseStrength)
    }

    @Test fun standard144pVideoUsesBalancedTextureBudgetWithoutAspectDistortion() {
        val target = VideoUpscaleTargetPolicy.resolve(
            sourceWidth = 256,
            sourceHeight = 144,
            displayWidth = 2960,
            displayHeight = 1440,
            maxLongEdge = VideoEnhancementProfile.BALANCED.upscaleMaxLongEdge,
            maxPixels = VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        assertEquals(VideoUpscaleTarget(2107, 1186), target)
        assertTrue(requireNotNull(target).longEdge.toLong() * target.shortEdge <= 2_500_000L)
    }

    @Test fun enhancementStagesDenoiseBeforeUpscalingAndDetailAfterwards() {
        assertEquals(
            listOf(
                VideoEnhancementStage.DENOISE,
                VideoEnhancementStage.UPSCALE,
                VideoEnhancementStage.DETAIL
            ),
            VideoEnhancementPolicy.processingOrder(includeUpscale = true)
        )
        assertEquals(
            listOf(VideoEnhancementStage.DENOISE, VideoEnhancementStage.DETAIL),
            VideoEnhancementPolicy.processingOrder(includeUpscale = false)
        )
    }

    @Test fun veryLowResolution128pVideoUpscalesWithoutExceedingBalancedPixelBudget() {
        val target = VideoUpscaleTargetPolicy.resolve(
            sourceWidth = 224,
            sourceHeight = 128,
            displayWidth = 2960,
            displayHeight = 1440,
            maxLongEdge = VideoEnhancementProfile.BALANCED.upscaleMaxLongEdge,
            maxPixels = VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        val actual = requireNotNull(target)
        assertTrue(actual.longEdge > 224)
        assertTrue(actual.shortEdge > 128)
        assertTrue(actual.longEdge.toLong() * actual.shortEdge <= 2_500_000L)
        assertEquals(7f / 4f, actual.longEdge.toFloat() / actual.shortEdge, 0.01f)
    }

    @Test fun lowResolutionVideoUpscalesToCappedFullHdTarget() {
        // Display-limited: a 1440-tall panel fits 640x360 at exactly 3x, which is
        // under the 1920 long-edge budget, so the display wins over the cap.
        val target = VideoUpscaleTargetPolicy.resolve(640, 360, 2960, 1440, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(1080, target?.shortEdge)
    }

    @Test fun theDeviceBudgetStillCapsUpscalingWhenTheDisplayIsBigger() {
        // 4K panel, Full-HD budget: the cap is the binding constraint.
        val target = VideoUpscaleTargetPolicy.resolve(640, 360, 3840, 2160, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(1080, target?.shortEdge)
    }

    @Test fun fullHdSourceIsNotUpscaledBeyondItsExistingResolution() {
        assertEquals(null, VideoUpscaleTargetPolicy.resolve(1920, 1080, 2960, 1440, 1920))
    }

    @Test fun fourByThreeSourceUsesDisplayBudgetWithoutChangingSourceAspectRatio() {
        val target = VideoUpscaleTargetPolicy.resolve(640, 480, 2400, 1080, 1920)
        assertEquals(1440, target?.longEdge)
        assertEquals(1080, target?.shortEdge)
    }

    @Test fun portraitSourceAndPortraitDisplayKeepFlexibleOrientationTarget() {
        // 360x640 (9:16) on 1080x2400: width-bound at 3x -> 1080x1920.
        val target = VideoUpscaleTargetPolicy.resolve(360, 640, 1080, 2400, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(1080, target?.shortEdge)
    }

    @Test fun ultrawideLowResolutionSourceRespectsTextureBudget() {
        // 1280x540 is already wider than the 1920 budget allows at 1.5x, so the
        // budget caps it at 1920x810 without touching the 21:9 aspect ratio.
        val target = VideoUpscaleTargetPolicy.resolve(1280, 540, 2960, 1440, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(810, target?.shortEdge)
    }

    @Test fun sixteenByNineSourceFillsDisplayBoxWithoutChangingAspectRatio() {
        val target = VideoUpscaleTargetPolicy.resolve(640, 360, 2960, 1440, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(1080, target?.shortEdge)
        assertEquals(16f / 9f, target!!.longEdge.toFloat() / target.shortEdge, 0.001f)
    }

    @Test fun sourceAspectRatioIsPreservedWhenDisplayIsMuchWiderThanFourByThreeVideo() {
        // 4:3 video on a 1440-tall panel is height-bound at exactly 3x, which
        // lands on the 1920 long-edge budget: 1920x1440. The frame is stretched
        // on both axes by the same factor, so 4:3 survives exactly.
        val target = VideoUpscaleTargetPolicy.resolve(640, 480, 2960, 1440, 1920)
        assertEquals(1920, target?.longEdge)
        assertEquals(1440, target?.shortEdge)
        assertEquals(4f / 3f, target!!.longEdge.toFloat() / target.shortEdge, 0.001f)
        assertTrue(target.longEdge.toLong() * target.shortEdge <= 1_920L * 1_440L)
    }

    /**
     * The reported device: a 356x852 portrait clip on a 1080x2340 phone.
     *
     * The panel is reported by Android in its natural orientation, so the old
     * long-edge comparison (852 vs 2340 after rotation, 1920 vs 2340 for
     * landscape) collapsed to ~1.0 and declared "source already fills display".
     * The clip was magnified 2.75x on screen and received nothing.
     */
    @Test fun reportedPortraitDeviceCaseIsNotMistakenForNativeResolution() {
        // The 356x852 clip is letterboxed to the window height, so the binding
        // axis is the height: 2340 / 852 = 2.746, while the width would allow
        // 1080 / 356 = 3.03. The old long-edge comparison reported 1.0.
        assertEquals(2.7465f, VideoUpscaleTargetPolicy.coverage(356, 852, 1080, 2340), 0.001f)

        val boost = resolutionBoost(356, 852, 1080, 2340)
        assertTrue("a 2.75x magnified clip must receive a strong boost, got $boost", boost > 0.85f)

        val target = VideoUpscaleTargetPolicy.resolve(356, 852, 1080, 2340, 2560, 2_500_000)
        assertTrue("Lanczos must have a target for a 356p source on a 1080p panel", target != null)
        // A 2.75x magnification must also be considered worth resampling at all.
        assertTrue(requireNotNull(target).longEdge > 852)
    }

    @Test fun veryLowResolutionSourcesSaturateTheBoostCurve() {
        // 144p is the worst case the request is about: it saturates the curve.
        assertEquals(1f, resolutionBoost(256, 144, 1080, 2340), 0.0001f)
        // 240p is width-bound at 2.5x on this panel, so it stays near the top.
        assertTrue(resolutionBoost(426, 240, 1080, 2340) > 0.8f)
    }

    @Test fun highQualitySourcesAreNotOverEnhanced() {
        // 1080p on a 1080-wide phone is native width: nothing to reconstruct.
        assertEquals(0f, resolutionBoost(1920, 1080, 1080, 2340), 0.0001f)
        // 720p is slightly narrower than the panel and must stay subtle.
        assertTrue(resolutionBoost(1280, 720, 1080, 2340) < 0.2f)
    }

    @Test fun boostIsMonotonicInMagnification() {
        // A 2160x3840 panel keeps all three sources inside the useful part of
        // the curve instead of saturating it, so the ordering is observable.
        val fullHd = resolutionBoost(1920, 1080, 2160, 3840)
        val sevenTwenty = resolutionBoost(1280, 720, 2160, 3840)
        val fourEighty = resolutionBoost(854, 480, 2160, 3840)
        assertTrue("480p must boost more than 720p", fourEighty > sevenTwenty)
        assertTrue("720p must boost more than 1080p", sevenTwenty > fullHd)
    }

    @Test fun coverageIsOrientationAgnostic() {
        // Landscape video on a portrait-reported panel and vice versa must agree.
        val landscape = VideoUpscaleTargetPolicy.coverage(640, 360, 1440, 2960)
        assertEquals(2.25f, landscape, 0.0001f)
        // Covering the same box with the picture rotated gives the same factor.
        assertEquals(landscape, VideoUpscaleTargetPolicy.coverage(360, 640, 2960, 1440), 0.0001f)
    }

    @Test fun highResolutionSourceIsNeverUpscaledOrForcedIntoSmallerTextureTarget() {
        assertEquals(null, VideoUpscaleTargetPolicy.resolve(3840, 2160, 2960, 1440, 1920))
        assertEquals(null, VideoUpscaleTargetPolicy.resolve(7680, 4320, 2960, 1440, 1920))
    }

    @Test fun invalidVideoOrDisplaySizeDisablesUpscalingSafely() {
        assertEquals(null, VideoUpscaleTargetPolicy.resolve(0, 360, 2960, 1440, 1920))
    }

    @Test fun gpuPipelineUsesPassthroughUntilAStageIsEnabledAndAcceptsLiveConfigUpdates() {
        val passthrough = VideoEnhancementPipelineConfig()
        assertFalse(passthrough.hasActiveStage)

        val active = VideoEnhancementPipelineConfig(
            denoiseEnabled = true,
            detailEnabled = true,
            aiBoostEnabled = true,
            denoiseStrength = 0.38f,
            detailStrength = 0.78f,
            contrastBoost = 0.12f,
            clarityStrength = 0.16f
        )
        assertTrue(active.hasActiveStage)

        val effect = VideoEnhancementPipelineEffect()
        effect.update(active)
        assertEquals(active, effect.currentConfig())
    }

    @Test fun disabledPipelineIgnoresStaleProfileStrengthsAndRemainsPassthrough() {
        val disabled = VideoEnhancementPipelineConfig(
            denoiseEnabled = false,
            detailEnabled = false,
            aiBoostEnabled = false,
            denoiseStrength = 0.50f,
            detailStrength = 1.02f,
            contrastBoost = 0.16f,
            clarityStrength = 0.22f
        )
        assertFalse(disabled.hasActiveStage)

        val effect = VideoEnhancementPipelineEffect(disabled)
        assertFalse(effect.currentConfig().hasActiveStage)
        effect.update(disabled.copy(aiBoostEnabled = true))
        assertTrue(effect.currentConfig().hasActiveStage)
    }

    @Test fun pipelineDiagnosticsCountOnePhysicalDrawAndItsActiveStages() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordPipelineProcessed(
            denoise = true,
            detail = true,
            presentationTimeUs = 42_000L
        )
        val metrics = VideoEnhancementMetrics.snapshot()
        assertEquals(1L, metrics.processedDraws)
        assertEquals(1L, metrics.denoiseDraws)
        assertEquals(1L, metrics.detailDraws)
        assertEquals(42_000L, metrics.lastPresentationTimeUs)
        VideoEnhancementMetrics.reset()
    }

    @Test fun shaderAndBridgeFailuresExposeTheExactDiagnosticStageAndCause() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordFailure(
            "shader_compile",
            IllegalStateException("GLSL compile failed at line 42")
        )

        val metrics = VideoEnhancementMetrics.snapshot()
        assertEquals("shader_compile", metrics.lastEffectName)
        assertTrue(metrics.lastFailure.orEmpty().contains("GLSL compile failed at line 42"))
        VideoEnhancementMetrics.reset()
    }

    @Test fun lowResolution720pAnd1080pSourcesKeepSpatialStagesEnabledAndCanUpscale() {
        val config = VideoEnhancementPipelineConfig(
            denoiseEnabled = true,
            detailEnabled = true,
            aiBoostEnabled = false,
            denoiseStrength = VideoEnhancementProfile.BALANCED.denoiseStrength,
            detailStrength = VideoEnhancementProfile.BALANCED.detailStrength,
            contrastBoost = VideoEnhancementProfile.BALANCED.contrastBoost,
            clarityStrength = VideoEnhancementProfile.BALANCED.clarityStrength
        )
        assertTrue(config.hasActiveStage)

        val target720p = VideoUpscaleTargetPolicy.resolve(
            1280, 720, 2960, 1440, 2560,
            VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        val target1080p = VideoUpscaleTargetPolicy.resolve(
            1920, 1080, 2960, 1440, 2560,
            VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        assertEquals(VideoUpscaleTarget(2107, 1186), target720p)
        assertEquals(VideoUpscaleTarget(2107, 1186), target1080p)
    }

    @Test fun profileUpscaleBudgetsMatchSupportedDisplayClasses() {
        assertEquals(1920, VideoEnhancementProfile.ECONOMY.upscaleMaxLongEdge)
        assertEquals(2560, VideoEnhancementProfile.BALANCED.upscaleMaxLongEdge)
        assertEquals(2960, VideoEnhancementProfile.ULTRA.upscaleMaxLongEdge)
        assertEquals(1_500_000, VideoEnhancementProfile.ECONOMY.upscaleMaxPixels)
        assertEquals(2_500_000, VideoEnhancementProfile.BALANCED.upscaleMaxPixels)
        assertEquals(3_500_000, VideoEnhancementProfile.ULTRA.upscaleMaxPixels)
    }

    @Test fun balancedAndUltraCanUseNote9ClassDisplayTargetsForLowResolutionVideo() {
        val balanced = VideoUpscaleTargetPolicy.resolve(
            640, 360, 2960, 1440,
            VideoEnhancementProfile.BALANCED.upscaleMaxLongEdge,
            VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        val ultra = VideoUpscaleTargetPolicy.resolve(
            640, 360, 2960, 1440,
            VideoEnhancementProfile.ULTRA.upscaleMaxLongEdge,
            VideoEnhancementProfile.ULTRA.upscaleMaxPixels
        )
        assertEquals(VideoUpscaleTarget(2107, 1186), balanced)
        assertEquals(VideoUpscaleTarget(2494, 1403), ultra)
    }

    @Test fun presetStrengthsScaleWithMagnificationButNeverAtNativeSize() {
        // The whole point of the boost-scaled strengths: a heavily magnified
        // source gets more gain, and a source that already matches the display
        // keeps the exact preset value bit-for-bit.
        assertEquals(1.00f, VideoEnhancementPolicy.detailStrengthFor(1.00f, 0f), 0.0001f)
        assertEquals(0.23f, VideoEnhancementPolicy.clarityStrengthFor(0.23f, 0f), 0.0001f)
        assertEquals(0.16f, VideoEnhancementPolicy.contrastBoostFor(0.16f, 0f), 0.0001f)
        assertEquals(0.08f, VideoEnhancementPolicy.vibranceStrengthFor(0.08f, 0f), 0.0001f)

        // 144p on a 1080p panel saturates the curve (boost 1.0).
        assertEquals(1.30f, VideoEnhancementPolicy.detailStrengthFor(1.00f, 1f), 0.0001f)
        assertEquals(0.3565f, VideoEnhancementPolicy.clarityStrengthFor(0.23f, 1f), 0.001f)
        assertEquals(0.208f, VideoEnhancementPolicy.contrastBoostFor(0.16f, 1f), 0.0001f)
        assertEquals(0.116f, VideoEnhancementPolicy.vibranceStrengthFor(0.08f, 1f), 0.001f)
    }

    @Test fun scaledPresetStrengthsStayInsideTheSafetyCeilings() {
        // The pipeline clamps these values; a scaled preset must never be
        // silently clipped back to the native-resolution ceiling, because that
        // is what made a correctly computed boost produce no visible change.
        val boost = 1f
        val detailCeiling = 1.20f + 0.40f * boost
        val contrastCeiling = 0.22f + 0.08f * boost
        val clarityCeiling = 0.30f + 0.20f * boost
        val ultra = VideoEnhancementProfile.ULTRA
        assertTrue(
            VideoEnhancementPolicy.detailStrengthFor(ultra.detailStrength, boost) <= detailCeiling
        )
        assertTrue(
            VideoEnhancementPolicy.contrastBoostFor(ultra.contrastBoost, boost) <= contrastCeiling
        )
        assertTrue(
            VideoEnhancementPolicy.clarityStrengthFor(ultra.clarityStrength, boost) <= clarityCeiling
        )
        // And the ceilings themselves are strictly above the native limits.
        assertTrue(detailCeiling > 1.20f)
        assertTrue(clarityCeiling > 0.30f)
    }

    @Test fun nativeResolutionClipNeverContactsEnhancedStrengths() {
        // 1080p on a 1080-wide phone: magnification 0.56, so the boost is 0 and
        // every strength must stay at the preset value. This is the promise that
        // already-high-quality video is left alone.
        val boost = resolutionBoost(1920, 1080, 1080, 2340)
        assertEquals(0f, boost, 0.0001f)
        assertEquals(1.00f, VideoEnhancementPolicy.detailStrengthFor(1.00f, boost), 0.0001f)
        assertEquals(0.30f, VideoEnhancementPolicy.clarityStrengthFor(0.30f, boost), 0.0001f)
    }

    @Test fun invalidWireValueFallsBackToBalanced() {
        assertEquals(VideoEnhancementProfile.BALANCED, VideoEnhancementProfile.fromWireValue("invalid"))
    }
    @Test fun droppedFramesCapUltraAtBalanced() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 35, false, 512,
            thermalStatus = 0,
            performanceCap = VideoEnhancementProfile.BALANCED
        )
        assertEquals(VideoEnhancementProfile.BALANCED, result.effective)
        assertEquals("dropped_frames", result.downgradeReason)
    }

    @Test fun severeThermalLimitIsNotOverriddenByPerformanceCap() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA, 35, false, 512,
            thermalStatus = 4,
            performanceCap = VideoEnhancementProfile.BALANCED
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
        assertEquals("thermal_severe", result.downgradeReason)
    }

    @Test fun droppedFrameCapNeverRaisesAnEconomyProfile() {
        val result = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ECONOMY, 35, false, 512,
            thermalStatus = 0,
            performanceCap = VideoEnhancementProfile.ULTRA
        )
        assertEquals(VideoEnhancementProfile.ECONOMY, result.effective)
    }

    @Test fun profilesExposeIncreasingBoundedVibranceStrengths() {
        assertEquals(0.04f, VideoEnhancementProfile.ECONOMY.vibranceStrength, 0.0001f)
        assertEquals(0.08f, VideoEnhancementProfile.BALANCED.vibranceStrength, 0.0001f)
        assertEquals(0.12f, VideoEnhancementProfile.ULTRA.vibranceStrength, 0.0001f)
    }

    @Test fun pipelineConfigTracksActiveStagesIndependentlyIncludingVibranceAndBypass() {
        val idle = VideoEnhancementPipelineConfig()
        assertFalse(idle.hasActiveStage)

        val vibranceOnly = VideoEnhancementPipelineConfig(
            denoiseEnabled = false,
            detailEnabled = false,
            vibranceStrength = 0.08f
        )
        assertTrue(vibranceOnly.hasActiveStage)
        assertFalse(vibranceOnly.detailEnabled)
        assertFalse(vibranceOnly.denoiseEnabled)

        val bypassed = vibranceOnly.copy(bypassed = true)
        assertFalse(bypassed.hasActiveStage)
        // Hold-to-compare must not detach the stage: the bypass is a shader
        // uniform, so the Media3 effect list stays byte-identical while the
        // compare button is pressed.
        assertTrue(bypassed.hasAttachedStage)
        assertTrue(vibranceOnly.hasAttachedStage)
    }

    // ---------------------------------------------------------------- resolution boost

    /** Production policy is exercised directly; no mirrored math in the test. */
    @Test fun adaptivePipelineGivesVeryLowResolutionSourcesMeaningfulSpatialWork() {
        val tuning = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED,
            sdkInt = 35,
            isLowRamDevice = false,
            memoryClassMb = 512,
            thermalStatus = 0
        )
        val result = VideoEnhancementPolicy.adapt(
            sourceWidth = 256,
            sourceHeight = 144,
            displayWidth = 1080,
            displayHeight = 2340,
            tuning = tuning,
            bitrate = 180_000,
            frameRate = 24f
        )
        assertTrue(result.validSource)
        assertTrue("144p on a phone must receive a strong resolution boost", result.resolutionBoost > 0.9f)
        assertTrue("144p must receive active denoise work", result.denoiseScale > 0.5f)
        assertTrue("144p must receive visible detail work", result.detailScale > 0.5f)
        assertTrue("144p must resolve a bounded upscale target", result.upscaleTarget != null)
    }

    @Test fun adaptivePipelineScalesDownNaturallyForHigherResolutionSources() {
        val tuning = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED,
            sdkInt = 35,
            isLowRamDevice = false,
            memoryClassMb = 512,
            thermalStatus = 0
        )
        val low = VideoEnhancementPolicy.adapt(426, 240, 1080, 2340, tuning, 180_000, 24f)
        val medium = VideoEnhancementPolicy.adapt(854, 480, 1080, 2340, tuning, 1_000_000, 30f)
        val high = VideoEnhancementPolicy.adapt(1920, 1080, 1080, 2340, tuning, 5_000_000, 30f)
        assertTrue(low.detailScale > medium.detailScale)
        assertTrue(medium.detailScale > high.detailScale)
        assertEquals(0f, high.resolutionBoost, 0.0001f)
        assertTrue("1080p may receive only light processing", high.detailScale in 0f..0.25f)
    }

    @Test fun criticalThermalStateDisablesSpatialEnhancementWithoutInvalidatingSource() {
        val tuning = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.ULTRA,
            sdkInt = 35,
            isLowRamDevice = false,
            memoryClassMb = 512,
            thermalStatus = 4
        )
        val result = VideoEnhancementPolicy.adapt(256, 144, 1080, 2340, tuning)
        assertTrue(result.validSource)
        assertEquals(0f, result.resolutionBoost, 0.0001f)
        assertEquals(0f, result.denoiseScale, 0.0001f)
        assertEquals(0f, result.detailScale, 0.0001f)
        assertEquals(null, result.upscaleTarget)
    }

    private fun resolutionBoost(
        sourceWidth: Int,
        sourceHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): Float = VideoUpscaleTargetPolicy.resolutionBoost(
        sourceWidth, sourceHeight, displayWidth, displayHeight
    )

    @Test fun portraitLowResolutionSourceReceivesFullUpscaleAndStrongBoost() {
        // Reported on-device case: 356x852 portrait source on a 1080x2340 phone.
        val target = VideoUpscaleTargetPolicy.resolve(
            sourceWidth = 356,
            sourceHeight = 852,
            displayWidth = 1080,
            displayHeight = 2340,
            maxLongEdge = VideoEnhancementProfile.BALANCED.upscaleMaxLongEdge,
            maxPixels = VideoEnhancementProfile.BALANCED.upscaleMaxPixels
        )
        // Letterboxed to the window height, so the long edge is the height.
        assertEquals(VideoUpscaleTarget(2340, 978), target)
        // The source is magnified 2.75x, which lands at ~91% of the boost
        // curve, so the shader uses its wide macro-contrast path instead of a
        // fixed sub-pixel-strength mask.
        assertEquals(0.9079f, resolutionBoost(356, 852, 1080, 2340), 0.001f)
    }

    @Test fun nativeResolutionSourceKeepsBoostLowSoEnhancementStaysSubtle() {
        val boost = resolutionBoost(1920, 1080, 2340, 1080)
        assertTrue("A 1080p source must not be sharpened like a 356p source", boost < 0.25f)
        assertTrue(boost >= 0f)
    }

    @Test fun boostIsBoundedAndZeroWhenTheSourceIsLargerThanTheDisplay() {
        assertEquals(1f, resolutionBoost(144, 144, 2160, 3840), 0.0001f)
        assertEquals(0f, resolutionBoost(3840, 2160, 1080, 2340), 0.0001f)
        assertEquals(0f, resolutionBoost(0, 0, 1080, 2340), 0.0001f)
    }

    @Test fun shaderConfigCarriesResolutionBoostButClampsIt() {
        val effect = VideoEnhancementPipelineEffect()
        effect.update(
            VideoEnhancementPipelineConfig(detailEnabled = true, resolutionBoost = 4f)
        )
        assertEquals(1f, effect.currentConfig().resolutionBoost, 0.0001f)
        assertTrue(effect.currentConfig().hasActiveStage)

        effect.update(effect.currentConfig().copy(resolutionBoost = -2f))
        assertEquals(0f, effect.currentConfig().resolutionBoost, 0.0001f)
        assertTrue(effect.currentConfig().hasActiveStage)
    }

    @Test fun everyPresetKeepsTheDetailStageVisibleOnCompressedSources() {
        // Regression guard: the macro-contrast term is scaled by low-res boost, so
        // presets must never fall back to strengths that round to no change.
        assertTrue(VideoEnhancementProfile.ECONOMY.detailStrength >= 0.70f)
        assertTrue(VideoEnhancementProfile.BALANCED.detailStrength >= 1.00f)
        assertTrue(VideoEnhancementProfile.ULTRA.detailStrength >= 1.15f)
        assertTrue(VideoEnhancementProfile.ECONOMY.contrastBoost >= 0.10f)
        assertTrue(VideoEnhancementProfile.ULTRA.clarityStrength >= 0.30f)
    }

    @Test fun pipelineEffectResolvesEffectivePassesWithoutForcingDetailOnVibranceOnly() {
        val effect = VideoEnhancementPipelineEffect(
            VideoEnhancementPipelineConfig(
                denoiseEnabled = false,
                detailEnabled = false,
                vibranceStrength = 0.10f
            )
        )
        assertTrue(effect.currentConfig().hasActiveStage)
        assertFalse(effect.currentConfig().detailEnabled)

        effect.update(
            VideoEnhancementPipelineConfig(
                denoiseEnabled = false,
                detailEnabled = false,
                vibranceStrength = 0.10f,
                bypassed = true
            )
        )
        assertFalse(effect.currentConfig().hasActiveStage)
    }

    @Test fun droppedFrameCapRecoveryStepsUpThenLiftsAndNeverSkips() {
        // A burst sets ECONOMY; a clean window lifts it one step at a time so a
        // return to full quality is gradual instead of a sudden re-stall.
        assertTrue(VideoEnhancementCapRecoveryPolicy.isDue(20_000L))
        assertFalse(VideoEnhancementCapRecoveryPolicy.isDue(19_999L))
        assertEquals(
            VideoEnhancementProfile.BALANCED,
            VideoEnhancementCapRecoveryPolicy.nextCap(VideoEnhancementProfile.ECONOMY)
        )
        assertNull(VideoEnhancementCapRecoveryPolicy.nextCap(VideoEnhancementProfile.BALANCED))
        assertNull(VideoEnhancementCapRecoveryPolicy.nextCap(VideoEnhancementProfile.ULTRA))
        // The default window is the one production uses; isDue must key off it.
        assertTrue(VideoEnhancementCapRecoveryPolicy.isDue(VideoEnhancementCapRecoveryPolicy.RECOVERY_WINDOW_MS))
        assertFalse(VideoEnhancementCapRecoveryPolicy.isDue(VideoEnhancementCapRecoveryPolicy.RECOVERY_WINDOW_MS - 1L))
        assertTrue(VideoEnhancementCapRecoveryPolicy.isDue(5L, recoveryWindowMs = 5L))
        assertFalse(VideoEnhancementCapRecoveryPolicy.isDue(0L, recoveryWindowMs = 5L))
        // recover() is the null-safe entry point the service calls: an
        // unthrottled session stays unthrottled, a capped one steps up once.
        assertNull(VideoEnhancementCapRecoveryPolicy.recover(null))
        assertEquals(
            VideoEnhancementProfile.BALANCED,
            VideoEnhancementCapRecoveryPolicy.recover(VideoEnhancementProfile.ECONOMY)
        )
        assertNull(VideoEnhancementCapRecoveryPolicy.recover(VideoEnhancementProfile.BALANCED))
    }

    @Test fun capRecoveryWindowIsLongEnoughToAvoidPresetFlapping() {
        // Shorter than the ~10 s diagnostics interval would let a burst and a
        // recovery alternate within one log window.
        assertTrue(VideoEnhancementCapRecoveryPolicy.RECOVERY_WINDOW_MS >= 10_000L)
    }

}
