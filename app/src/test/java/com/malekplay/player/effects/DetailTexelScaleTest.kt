package com.malekplay.player.effects

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailTexelScaleTest {
    @Test fun decodedInputWithoutLanczosUsesSourceTexels() {
        assertEquals(1f, VideoUpscaleTargetPolicy.detailTexelScale(320, 180, null), 0f)
        assertEquals(1f, VideoUpscaleTargetPolicy.detailTexelScale(1920, 1080, null), 0f)
    }

    @Test fun targetBelowDisplayAndBudgetLimitedTargetsUseActualScale() {
        val target = VideoUpscaleTargetPolicy.resolve(320, 180, 3840, 2160, 1280, 921600)!!
        assertEquals(4f, VideoUpscaleTargetPolicy.detailTexelScale(320, 180, target), 0f)
        assertEquals(4f, VideoUpscaleTargetPolicy.detailTexelScale(180, 320, target), 0f)
        val budget = VideoUpscaleTargetPolicy.resolve(320, 180, 3840, 2160, 3840, 230400)!!
        assertEquals(2f, VideoUpscaleTargetPolicy.detailTexelScale(320, 180, budget), 0f)
    }

    @Test fun invalidSourcesAndSafetyBounds() {
        assertEquals(1f, VideoUpscaleTargetPolicy.detailTexelScale(0, -1, VideoUpscaleTarget(1280, 720)), 0f)
        assertEquals(1f, VideoUpscaleTargetPolicy.detailTexelScale(1920, 1080, VideoUpscaleTarget(1920, 1080)), 0f)
        assertEquals(16f, VideoUpscaleTargetPolicy.detailTexelScale(10, 10, VideoUpscaleTarget(4000, 4000)), 0f)
    }
}
