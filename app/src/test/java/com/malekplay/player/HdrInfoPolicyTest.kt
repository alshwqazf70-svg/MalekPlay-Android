package com.malekplay.player

import com.malekplay.ui.player.video.HdrInfoPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HdrInfoPolicy is the localization-free half of the stats sheet: it reports
 * which HDR facts exist and the composable maps them to string resources.
 */
class HdrInfoPolicyTest {
    @Test
    fun displayCapabilitiesListsOnlyRecognizedTypes() {
        assertEquals(
            listOf("HDR10", "HLG"),
            HdrInfoPolicy.displayCapabilities(intArrayOf(2, 3, 99))
        )
    }

    @Test
    fun emptyDisplayCapabilitiesAreExplicit() {
        assertEquals(emptyList<String>(), HdrInfoPolicy.displayCapabilities(null))
        assertEquals(emptyList<String>(), HdrInfoPolicy.displayCapabilities(intArrayOf()))
        assertEquals(emptyList<String>(), HdrInfoPolicy.displayCapabilities(intArrayOf(99)))
    }

    @Test
    fun recognizesDolbyVisionFromCodecString() {
        assertTrue(HdrInfoPolicy.isDolbyVision("dvhe.08.06"))
        assertEquals(
            HdrInfoPolicy.Kind.DOLBY_VISION,
            HdrInfoPolicy.streamTransferKind("dvhe.08.06", 6)
        )
    }

    @Test
    fun recognizesPqAndHlgTransfers() {
        assertEquals(HdrInfoPolicy.Kind.HDR10_PQ, HdrInfoPolicy.streamTransferKind("avc1", 6))
        assertEquals(HdrInfoPolicy.Kind.HLG, HdrInfoPolicy.streamTransferKind("hev1", 7))
        assertEquals(HdrInfoPolicy.Kind.SDR_UNKNOWN, HdrInfoPolicy.streamTransferKind("avc1", null))
        assertFalse(HdrInfoPolicy.isDolbyVision("avc1"))
    }
}
