package com.malekplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnhancementDisplaySizeTest {
    @Test fun acceptsPortraitLandscapeAndEmbeddedSurfaces() {
        listOf(1080 to 2340, 2340 to 1080, 640 to 360).forEach {
            assertEquals(it, EnhancementDisplaySize.validSize(it.first, it.second))
        }
    }

    @Test fun rejectsMissingDestroyedAndUnknownSurfaces() {
        listOf(0 to 0, 1080 to 0, -1 to -1, Int.MAX_VALUE to Int.MAX_VALUE).forEach {
            assertNull(EnhancementDisplaySize.validSize(it.first, it.second))
        }
    }
}
