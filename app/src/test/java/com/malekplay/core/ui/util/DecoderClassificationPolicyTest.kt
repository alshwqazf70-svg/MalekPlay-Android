package com.malekplay.core.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

class DecoderClassificationPolicyTest {
    @Test
    fun api23To28ClassifiesKnownSoftwareAndHardwareNamesAndLeavesUnknownNamesUnknown() {
        listOf(23, 26, 28).forEach { api ->
            assertEquals(
                DecoderInfo.Acceleration.SOFTWARE,
                DecoderClassificationPolicy.classify("OMX.google.h264.decoder", api)
            )
            assertEquals(
                DecoderInfo.Acceleration.SOFTWARE,
                DecoderClassificationPolicy.classify("c2.android.avc.decoder", api)
            )
            assertEquals(
                DecoderInfo.Acceleration.HARDWARE,
                DecoderClassificationPolicy.classify("OMX.qcom.video.decoder.avc", api)
            )
            assertEquals(
                DecoderInfo.Acceleration.UNKNOWN,
                DecoderClassificationPolicy.classify("vendor.decoder.avc", api)
            )
        }
    }

    @Test
    fun api29AndLaterRequiresThePlatformAccelerationResult() {
        assertEquals(
            DecoderInfo.Acceleration.UNKNOWN,
            DecoderClassificationPolicy.classify("OMX.qcom.video.decoder.avc", 29)
        )
        assertEquals(
            DecoderInfo.Acceleration.SOFTWARE,
            DecoderClassificationPolicy.classify(
                "custom.codec", 36, DecoderInfo.Acceleration.SOFTWARE
            )
        )
    }
}
