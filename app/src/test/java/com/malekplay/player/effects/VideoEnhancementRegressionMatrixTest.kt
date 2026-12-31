package com.malekplay.player.effects

import org.junit.Assert.*
import org.junit.Test

/** Exercises production policy across source classes, output geometry and device budgets. */
class VideoEnhancementRegressionMatrixTest {
    private val heights = listOf(128, 144, 240, 360, 480, 720, 1080, 1088, 1440, 2160, 4320)
    private val displays = listOf(320 to 180, 1920 to 1080, 3840 to 2160, 7680 to 4320)

    @Test fun lowResolutionPrioritiesRemainOrderedAndHighResolutionHasNoUnrequestedUpscale() {
        val tuning = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.BALANCED, 35, false, 512)
        val lowResolution = listOf(144, 240, 360, 480).map { height ->
            VideoEnhancementPolicy.adapt(height * 16 / 9, height, 1080, 1920, tuning)
        }
        assertTrue(lowResolution.all { it.validSource && it.upscaleTarget != null })
        lowResolution.zipWithNext().forEach { (lower, higher) ->
            assertTrue(lower.denoiseScale > higher.denoiseScale)
            assertTrue(lower.detailScale > higher.detailScale)
        }

        val highResolution = VideoEnhancementPolicy.adapt(3840, 2160, 1080, 1920, tuning)
        assertNull(highResolution.upscaleTarget)
        assertTrue(highResolution.detailScale < lowResolution.last().detailScale)
    }

    @Test fun phoneDisplayLowResolutionSourcesReceiveRealUpscaleAndDetailWork() {
        val tuning = VideoEnhancementPolicy.resolve(
            VideoEnhancementProfile.BALANCED, 35, false, 512
        )
        val sources = listOf(256 to 144, 426 to 240, 640 to 360, 854 to 480)
        val plans = sources.map { (width, height) ->
            VideoEnhancementPolicy.adapt(width, height, 1080, 2340, tuning)
        }

        plans.forEachIndexed { index, plan ->
            assertTrue("Source ${sources[index]} did not resolve", plan.validSource)
            assertTrue("Source ${sources[index]} did not get an upscale target", plan.upscaleTarget != null)
            assertTrue("Source ${sources[index]} received too little detail work", plan.detailScale > 0.04f)
            assertTrue("Source ${sources[index]} did not receive denoise tuning", plan.denoiseScale > 0f)
            val target = requireNotNull(plan.upscaleTarget)
            assertTrue(target.longEdge > maxOf(sources[index].first, sources[index].second))
            assertTrue(target.longEdge.toLong() * target.shortEdge <= tuning.effective.upscaleMaxPixels)
            assertTrue(VideoUpscaleTargetPolicy.detailTexelScale(sources[index].first, sources[index].second, target) > 1f)
        }
        plans.zipWithNext().forEach { (lowerResolution, higherResolution) ->
            assertTrue("Low-resolution boost should not grow as source quality rises", lowerResolution.resolutionBoost >= higherResolution.resolutionBoost)
        }
    }

    @Test fun disabledAndBypassedEnhancementRemainPassThroughAcrossResolutionClasses() {
        val disabled = VideoEnhancementPipelineConfig()
        assertFalse(disabled.hasActiveStage)
        listOf(144, 240, 360, 480, 1080, 2160).forEach { height ->
            val enabled = disabled.copy(
                detailEnabled = true,
                detailStrength = 1f,
                resolutionBoost = if (height <= 480) 1f else 0f
            )
            assertTrue(enabled.hasActiveStage)
            assertFalse(enabled.copy(bypassed = true).hasActiveStage)
            // The bypassed stage stays attached to the effect graph so releasing
            // the compare gesture never triggers an effect-list rebuild.
            assertTrue(enabled.copy(bypassed = true).hasAttachedStage)
        }
    }

    @Test fun everyResolutionAndOrientationRespectsTheEffectiveTextureBudget() {
        VideoEnhancementProfile.entries.forEach { profile ->
            listOf(23, 26, 29, 30, 34, 35).forEach { sdk ->
                listOf<Int?>(null, 0, 2, 3, 4).forEach { heat ->
                    val tuning = VideoEnhancementPolicy.resolve(profile, sdk, false, 512, heat)
                    heights.forEach { height ->
                        val width = height * 16 / 9
                        displays.forEach { (dw, dh) ->
                            val plan = VideoEnhancementPolicy.adapt(width, height, dw, dh, tuning)
                            assertTrue(plan.validSource)
                            assertEquals(plan, VideoEnhancementPolicy.adapt(height, width, dh, dw, tuning))
                            assertBounded(plan)
                            plan.upscaleTarget?.let { target ->
                                assertTrue(target.longEdge > width)
                                assertTrue(target.shortEdge > height)
                                assertTrue(target.longEdge <= tuning.effective.upscaleMaxLongEdge)
                                assertTrue(target.longEdge.toLong() * target.shortEdge <= tuning.effective.upscaleMaxPixels)
                                assertEquals(width.toFloat() / height, target.longEdge.toFloat() / target.shortEdge, 0.01f)
                            }
                            if (!tuning.spatialProcessingAllowed) {
                                assertNull(plan.upscaleTarget)
                                assertEquals(0f, plan.detailScale, 0f)
                                assertEquals(0f, plan.denoiseScale, 0f)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun googleFlagsStayIndependentAcrossAllUserChoiceCombinationsAndSourceClasses() {
        val tuning = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.ULTRA, 35, false, 512)
        heights.forEach { height ->
            displays.forEach { (dw, dh) ->
                val adaptive = VideoEnhancementPolicy.adapt(height * 16 / 9, height, dw, dh, tuning)
                for (upscale in listOf(false, true)) for (denoise in listOf(false, true)) {
                    val request = VideoEnhancementRequest(upscale, denoise, vibrance = false)
                    val plan = GoogleVideoEnhancementPolicy.resolve(adaptive, request, tuning)
                    assertEquals(upscale && adaptive.upscaleTarget != null, plan.upscaleVideo)
                    assertEquals(denoise && adaptive.denoiseScale >= 0.20f, plan.denoiseVideo)
                    // Google has no vibrance option. When vibrance is requested, route the
                    // combined request to the internal GPU pipeline instead of silently
                    // discarding the color stage or running only the spatial stages.
                    val withVibrance = GoogleVideoEnhancementPolicy.resolve(
                        adaptive, request.copy(vibrance = true), tuning
                    )
                    assertFalse(withVibrance.upscaleVideo)
                    assertFalse(withVibrance.denoiseVideo)
                    assertFalse(withVibrance.needsSession)
                    assertEquals(plan.upscaleVideo || plan.denoiseVideo, plan.needsSession)
                }
            }
        }
    }

    @Test fun missingAndMalformedMetadataCannotCreateNonFiniteStrengthsOrInventUpscaling() {
        val tuning = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.BALANCED, 35, true, 128)
        listOf(-1, 0, 120_000, Int.MAX_VALUE).forEach { bitrate ->
            listOf(-1f, 0f, 24f, 60f, Float.NaN, Float.POSITIVE_INFINITY).forEach { fps ->
                listOf(0 to 0, -1 to 1080, 1920 to -1).forEach { (dw, dh) ->
                    val adaptive = VideoEnhancementPolicy.adapt(640, 360, dw, dh, tuning, bitrate, fps)
                    assertTrue(adaptive.validSource)
                    assertNull(adaptive.upscaleTarget)
                    assertBounded(adaptive)
                    if (bitrate <= 0 || !fps.isFinite() || fps !in 1f..240f) {
                        assertEquals(0.35f, adaptive.compressionPressure, 0f)
                    }
                }
            }
        }
        listOf(0 to 360, 640 to 0, -1 to -1).forEach { (w, h) ->
            assertEquals(AdaptiveVideoEnhancement(), VideoEnhancementPolicy.adapt(w, h, 3840, 2160, tuning))
        }
    }

    @Test fun publishedVisibleSizesAreNotGuessedFromCodedPaddingOrOrientation() {
        assertEquals(1920 to 1088, VisibleVideoDimensions.resolve(1920, 1088))
        assertEquals(1920 to 1080, VisibleVideoDimensions.resolve(1920, 1080))
        assertEquals(852 to 356, VisibleVideoDimensions.resolve(356, 852, -90))
        assertEquals(852 to 356, VisibleVideoDimensions.resolve(356, 852, 450))
        assertEquals(1080 to 1440, VisibleVideoDimensions.resolve(720, 1080, 270, 2f))
        assertNull(VisibleVideoDimensions.resolve(1920, 1080, 45))
        assertNull(VisibleVideoDimensions.resolve(1920, 1080, pixelRatio = 0f))
        assertNull(VisibleVideoDimensions.resolve(1920, 1080, pixelRatio = Float.POSITIVE_INFINITY))
    }

    @Test fun thermalMemoryAndDroppedFrameCapsNeverPromoteTheRequestedProfile() {
        VideoEnhancementProfile.entries.forEach { requested ->
            listOf(false, true).forEach { lowRam ->
                listOf(128, 256, 512).forEach { memory ->
                    VideoEnhancementProfile.entries.forEach { cap ->
                        (0..6).forEach { heat ->
                            val tuning = VideoEnhancementPolicy.resolve(requested, 35, lowRam, memory, heat, cap)
                            assertTrue(tuning.effective.ordinal <= requested.ordinal)
                            assertTrue(tuning.effective.ordinal <= cap.ordinal)
                            if (lowRam || memory < 256 || heat >= 3) {
                                assertEquals(VideoEnhancementProfile.ECONOMY, tuning.effective)
                            }
                            val adaptive = VideoEnhancementPolicy.adapt(256, 144, 3840, 2160, tuning)
                            assertBounded(adaptive)
                            if (heat >= 3) {
                                assertFalse(GoogleVideoEnhancementPolicy.resolve(adaptive, VideoEnhancementRequest(), tuning).needsSession)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun assertBounded(plan: AdaptiveVideoEnhancement) {
        assertTrue(plan.magnification.isFinite() && plan.magnification >= 0f)
        listOf(plan.resolutionBoost, plan.compressionPressure, plan.denoiseScale, plan.detailScale).forEach {
            assertTrue("Invalid adaptive strength: $it", it.isFinite() && it in 0f..1f)
        }
    }
}
