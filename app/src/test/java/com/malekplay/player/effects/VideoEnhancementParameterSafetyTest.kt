package com.malekplay.player.effects

import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class VideoEnhancementParameterSafetyTest {
    @Test fun nonFiniteSettingsCannotReachShaderUniforms() {
        val effect = VideoEnhancementPipelineEffect()
        effect.update(VideoEnhancementPipelineConfig(
            denoiseStrength = Float.NaN, detailStrength = Float.POSITIVE_INFINITY,
            clarityStrength = Float.NaN, contrastBoost = Float.NEGATIVE_INFINITY,
            vibranceStrength = Float.NaN, compressionPressure = Float.POSITIVE_INFINITY,
            resolutionBoost = Float.NaN, sourceTexelScale = Float.NaN
        ))
        val safe = effect.currentConfig()
        assertEquals(0f, safe.denoiseStrength, 0f)
        assertEquals(0f, safe.detailStrength, 0f)
        assertEquals(0f, safe.clarityStrength, 0f)
        assertEquals(0f, safe.contrastBoost, 0f)
        assertEquals(0f, safe.vibranceStrength, 0f)
        assertEquals(0f, safe.compressionPressure, 0f)
        assertEquals(0f, safe.resolutionBoost, 0f)
        assertEquals(1f, safe.sourceTexelScale, 0f)
    }
}
