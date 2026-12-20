package com.malekplay.player

import com.malekplay.ui.player.video.PlayerZoomPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerZoomPolicyTest {
    @Test fun panUsesSurfaceDimensionsAndResetsAtNaturalSize() {
        assertEquals(50f, PlayerZoomPolicy.clampPan(500f, 100, 2f), 0f)
        assertEquals(-25f, PlayerZoomPolicy.clampPan(-500f, 50, 2f), 0f)
        assertEquals(0f, PlayerZoomPolicy.clampPan(500f, 100, 1f), 0f)
        assertEquals(0f, PlayerZoomPolicy.clampPan(Float.NaN, 100, 2f), 0f)
        assertEquals(0f, PlayerZoomPolicy.clampPan(20f, 0, 2f), 0f)
    }
    @Test
    fun scalesWithinSupportedRange() {
        assertEquals(1.5f, PlayerZoomPolicy.scaleBy(1f, 1.5f), 0.0001f)
        assertEquals(3f, PlayerZoomPolicy.scaleBy(2f, 2f), 0.0001f)
        assertEquals(1f, PlayerZoomPolicy.scaleBy(1.5f, 0.1f), 0.0001f)
    }

    @Test
    fun rejectsInvalidScaleFactorsWithoutBreakingCurrentZoom() {
        assertEquals(2f, PlayerZoomPolicy.scaleBy(2f, Float.NaN), 0.0001f)
        assertEquals(2f, PlayerZoomPolicy.scaleBy(2f, Float.POSITIVE_INFINITY), 0.0001f)
        assertEquals(2f, PlayerZoomPolicy.scaleBy(2f, -1f), 0.0001f)
    }

    @Test
    fun normalizesInvalidCurrentScale() {
        assertEquals(1f, PlayerZoomPolicy.scaleBy(Float.NaN, 2f), 0.0001f)
        assertEquals(3f, PlayerZoomPolicy.scaleBy(8f, 1f), 0.0001f)
    }
}
