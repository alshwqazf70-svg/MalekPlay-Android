package com.malek.videodoctor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeRangeBoundaryTest {
    private val endUs = 59L * 60L * 1_000_000L

    @Test
    fun sampleBeforeEndDoesNotStop() {
        assertFalse(shouldStopBeforeSample("video/avc", endUs - 1L, endUs, false))
    }

    @Test
    fun sampleExactlyAtEndDoesNotStop() {
        assertFalse(shouldStopBeforeSample("video/avc", endUs, endUs, true))
    }

    @Test
    fun reorderedVideoSampleAfterEndDoesNotStopUntilSyncBoundary() {
        assertFalse(shouldStopBeforeSample("video/avc", endUs + 33_000L, endUs, false))
    }

    @Test
    fun nextVideoSyncSampleAfterEndStopsSafely() {
        assertTrue(shouldStopBeforeSample("video/avc", endUs + 66_000L, endUs, true))
    }

    @Test
    fun audioSampleAfterEndStopsImmediately() {
        assertTrue(shouldStopBeforeSample("audio/mp4a-latm", endUs + 21_000L, endUs, false))
    }

    @Test
    fun exhaustedExtractorStops() {
        assertTrue(shouldStopBeforeSample("video/avc", -1L, endUs, false))
    }
}
