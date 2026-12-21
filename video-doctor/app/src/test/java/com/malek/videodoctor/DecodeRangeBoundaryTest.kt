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

    @Test
    fun decoderCoverageWarnsWhenInputsReachEndButDecodedFramesStopEarly() {
        assertTrue(decoderCoverageWarning(endUs, endUs - 150_000_000L, endUs))
    }

    @Test
    fun decoderCoverageDoesNotWarnWhenOutputReachesEnd() {
        assertFalse(decoderCoverageWarning(endUs, endUs - 33_000L, endUs))
    }

    @Test
    fun decoderCoverageDoesNotWarnWhenInputsNeverReachedEnd() {
        assertFalse(decoderCoverageWarning(endUs - 10_000_000L, endUs - 20_000_000L, endUs))
    }

    @Test
    fun simultaneousTrackEarlyStopIsDetected() {
        assertTrue(bothTracksStopEarly(endUs, endUs - 150_000_000L, endUs, endUs - 149_000_000L, endUs))
    }

    @Test
    fun simultaneousTrackEarlyStopIsNotReportedIfOneTrackReachesEnd() {
        assertFalse(bothTracksStopEarly(endUs, endUs - 150_000_000L, endUs, endUs - 33_000L, endUs))
    }

    @Test
    fun missingOutputTimestampCountsAsEarlyStopWhenInputReachedEnd() {
        assertTrue(bothTracksStopEarly(endUs, -1L, endUs, endUs - 150_000_000L, endUs))
    }
}
