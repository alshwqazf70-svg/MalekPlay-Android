package com.malekplay.player.effects

import org.junit.Assert.*
import org.junit.Test

class GoogleVideoEnhancementPolicyTest {
    private val cool = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.BALANCED, 35, false, 512)
    private fun adaptive(height: Int, displayHeight: Int = 2160, tuning: VideoEnhancementTuning = cool) =
        VideoEnhancementPolicy.adapt(height * 16 / 9, height, displayHeight * 16 / 9, displayHeight, tuning)

    @Test fun bothBackendsShareTheSameSourceDisplayAndGpuDecision() {
        listOf(144, 240, 360, 480, 720, 1080, 1088, 1440, 2160, 4320).forEach { height ->
            val source = adaptive(height)
            val google = GoogleVideoEnhancementPolicy.resolve(source, VideoEnhancementRequest(vibrance = false), cool)
            assertEquals(source.upscaleTarget != null, google.upscaleVideo)
            assertEquals(source.denoiseScale >= 0.20f, google.denoiseVideo)
        }
        assertTrue(GoogleVideoEnhancementPolicy.resolve(adaptive(1088), VideoEnhancementRequest(vibrance = false), cool).upscaleVideo)
        assertFalse(GoogleVideoEnhancementPolicy.resolve(adaptive(2160), VideoEnhancementRequest(vibrance = false), cool).needsSession)
    }

    @Test fun sessionOptionsRespectIndependentUserChoicesAndAvoidNativeSizeUpscaling() {
        val denoise = GoogleVideoEnhancementPolicy.resolve(adaptive(360, 360), VideoEnhancementRequest(upscale = false, vibrance = false), cool)
        assertFalse(denoise.upscaleVideo)
        assertTrue(denoise.denoiseVideo)
        val upscale = GoogleVideoEnhancementPolicy.resolve(adaptive(360), VideoEnhancementRequest(denoise = false, vibrance = false), cool)
        assertTrue(upscale.upscaleVideo)
        assertFalse(upscale.denoiseVideo)
        assertFalse(GoogleVideoEnhancementPolicy.resolve(adaptive(360), VideoEnhancementRequest(false, false), cool).needsSession)
    }

    @Test fun vibranceRequestsUseInternalPipelineInsteadOfDroppingColorProcessing() {
        val source = adaptive(360)
        val combined = GoogleVideoEnhancementPolicy.resolve(
            source, VideoEnhancementRequest(upscale = true, denoise = true, vibrance = true), cool
        )
        assertFalse(combined.needsSession)
        assertFalse(combined.upscaleVideo)
        assertFalse(combined.denoiseVideo)

        val spatialOnly = GoogleVideoEnhancementPolicy.resolve(
            source, VideoEnhancementRequest(upscale = true, denoise = true, vibrance = false), cool
        )
        assertTrue(spatialOnly.needsSession)
        assertTrue(spatialOnly.upscaleVideo)
        assertTrue(spatialOnly.denoiseVideo)
    }

    @Test fun missingSourceAndSevereHeatNeverCreateAnUnnecessaryGoogleSession() {
        assertFalse(GoogleVideoEnhancementPolicy.resolve(AdaptiveVideoEnhancement(), VideoEnhancementRequest(vibrance = false), cool).needsSession)
        listOf(3, 4, 5, 6).forEach { heat ->
            val tuning = VideoEnhancementPolicy.resolve(VideoEnhancementProfile.ULTRA, 35, false, 512, heat)
            assertFalse(GoogleVideoEnhancementPolicy.resolve(adaptive(360, tuning = tuning), VideoEnhancementRequest(vibrance = false), tuning).needsSession)
        }
    }
}
