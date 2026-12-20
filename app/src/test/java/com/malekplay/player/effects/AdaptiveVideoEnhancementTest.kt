package com.malekplay.player.effects

import org.junit.Assert.*
import org.junit.Test

class AdaptiveVideoEnhancementTest {
    private val cool = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.BALANCED, 35, false, 512)
    private fun plan(height: Int, displayHeight: Int = 2160, tuning: VideoEnhancementTuning = cool) =
        VideoEnhancementPolicy.adapt(height * 16 / 9, height, displayHeight * 16 / 9, displayHeight, tuning)

    @Test fun intensityDeclinesContinuouslyAcrossSourceResolutionsWithoutAnEligibilityCeiling() {
        val plans = listOf(144, 240, 360, 480, 720, 1080, 1088, 1440, 2160, 4320).map { plan(it) }
        assertTrue(plans.all { it.validSource })
        plans.zipWithNext().forEach { (a, b) ->
            assertTrue(a.detailScale > b.detailScale)
            assertTrue(a.denoiseScale > b.denoiseScale)
        }
        assertTrue(plan(144).detailScale > 0.85f)
        assertTrue(plan(480).detailScale in 0.4f..0.7f)
        assertTrue(plan(1080).detailScale < 0.2f)
        assertTrue(plan(2160).detailScale < 0.04f)
        assertNotNull(plan(1088).upscaleTarget)
    }

    @Test fun orientationMissingDimensionsAndSourceEligibilityAreSeparateFromDisplayUpscaling() {
        val landscape = VideoEnhancementPolicy.adapt(640, 360, 1920, 1080, cool)
        val portrait = VideoEnhancementPolicy.adapt(360, 640, 1080, 1920, cool)
        assertEquals(landscape, portrait)
        val embedded = VideoEnhancementPolicy.adapt(640, 360, 320, 180, cool)
        assertNull(embedded.upscaleTarget)
        assertTrue(embedded.detailScale > 0f)
        val missingDisplay = VideoEnhancementPolicy.adapt(640, 360, 0, -1, cool)
        assertTrue(missingDisplay.validSource)
        assertNull(missingDisplay.upscaleTarget)
        assertTrue(missingDisplay.detailScale.isFinite())
        assertEquals(AdaptiveVideoEnhancement(), VideoEnhancementPolicy.adapt(0, -1, 1920, 1080, cool))
    }

    @Test fun compressionIncreasesDenoiseWhileReducingSharpeningAndThermalStateBoundsBoth() {
        val clean = VideoEnhancementPolicy.adapt(640, 360, 1920, 1080, cool, 4_000_000, 30f)
        val compressed = VideoEnhancementPolicy.adapt(640, 360, 1920, 1080, cool, 120_000, 30f)
        assertTrue(compressed.denoiseScale > clean.denoiseScale)
        assertTrue(compressed.detailScale < clean.detailScale)
        val severe = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.ULTRA, 35, false, 512, 3)
        assertTrue(plan(360, tuning = severe).detailScale < plan(360).detailScale)
        val critical = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.ULTRA, 35, false, 512, 4)
        assertEquals(0f, plan(360, tuning = critical).denoiseScale, 0f)
        assertNull(plan(360, tuning = critical).upscaleTarget)
    }

    @Test fun visibleDimensionsRespectPublishedCropRotationAndPixelAspectWithoutCodedPaddingRules() {
        assertEquals(1920 to 1080, VisibleVideoDimensions.resolve(1920, 1080))
        assertEquals(1080 to 1920, VisibleVideoDimensions.resolve(1920, 1080, 90))
        assertEquals(1440 to 1080, VisibleVideoDimensions.resolve(720, 1080, pixelRatio = 2f))
        assertEquals(7680 to 4320, VisibleVideoDimensions.resolve(7680, 4320))
        assertNull(VisibleVideoDimensions.resolve(0, 1080))
        assertNull(VisibleVideoDimensions.resolve(1920, 1080, pixelRatio = Float.NaN))
    }
}
