package com.malekplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnhancementDisplaySizeTest {
    @Test fun visibleOutputBeatsRedirectedInputAndDefaultDisplay() {
        assertEquals(640 to 360, EnhancementDisplaySize.resolve(640 to 360, 256 to 144, 3840 to 2160, 1080 to 2340))
        assertEquals(360 to 640, EnhancementDisplaySize.resolve(360 to 640, 256 to 144, 2160 to 3840, 1080 to 2340))
    }

    @Test fun fallbackOrderHandlesRecreationEmbeddedAndExternalDisplays() {
        assertEquals(800 to 450, EnhancementDisplaySize.resolve(null, 800 to 450, 3840 to 2160, 1080 to 2340))
        assertEquals(3840 to 2160, EnhancementDisplaySize.resolve(0 to 0, null, 3840 to 2160, 1080 to 2340))
        assertEquals(1080 to 2340, EnhancementDisplaySize.resolve(null, -1 to -1, null, 1080 to 2340))
        assertEquals(0 to 0, EnhancementDisplaySize.resolve(null, null, null, null))
    }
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
