package com.malek.videodoctor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp4PayloadDiagnosticsTest {
    @Test fun stscDescriptionIndexChangesAtTheDeclaredChunkBoundary() {
        val entries = listOf(
            Mp4PayloadDiagnostics.StscEntry(1L, 4L, 1L),
            Mp4PayloadDiagnostics.StscEntry(3L, 2L, 2L)
        )
        assertEquals(1L, Mp4PayloadDiagnostics.stscEntryForChunk(1L, entries)?.descriptionIndex)
        assertEquals(1L, Mp4PayloadDiagnostics.stscEntryForChunk(2L, entries)?.descriptionIndex)
        assertEquals(2L, Mp4PayloadDiagnostics.stscEntryForChunk(3L, entries)?.descriptionIndex)
        assertEquals(2L, Mp4PayloadDiagnostics.stscEntryForChunk(5L, entries)?.descriptionIndex)
        assertNull(Mp4PayloadDiagnostics.stscEntryForChunk(0L, entries))
        assertNull(Mp4PayloadDiagnostics.stscEntryForChunk(1L, emptyList()))
    }

    @Test fun acceptsSampleWhoseWholeByteRangeIsInsideMdatAndBeforeNextSample() {
        assertTrue(Mp4PayloadDiagnostics.isSampleRangeSafe(120L, 20, 100L, 300L, 140L, 160L))
    }

    @Test fun rejectsSampleOutsideMdat() {
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(90L, 20, 100L, 300L, 140L, 160L))
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(290L, 20, 100L, 300L, null, 310L))
    }

    @Test fun rejectsZeroOrNegativeSampleSizesAsUnreadablePayload() {
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(120L, 0, 100L, 300L, 140L, 160L))
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(120L, -1, 100L, 300L, 140L, 160L))
    }

    @Test fun rejectsOverlapWithFollowingSampleOrChunkEnd() {
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(120L, 25, 100L, 300L, 140L, 180L))
        assertFalse(Mp4PayloadDiagnostics.isSampleRangeSafe(120L, 25, 100L, 300L, null, 140L))
    }

    @Test fun acceptsValidAvcConfigurationAndReadsItsNalLengthWidth() {
        val avcc = byteArrayOf(1, 100, 0, 31, 0xff.toByte(), 0xe1.toByte(),
            0, 2, 0x67, 1, 1, 0, 2, 0x68, 1)
        assertEquals(4, Mp4PayloadDiagnostics.avcLengthSizeFromConfig(avcc))
    }

    @Test fun rejectsTruncatedAvcConfigurationParameterSets() {
        val truncated = byteArrayOf(1, 100, 0, 31, 0xff.toByte(), 0xe1.toByte(), 0, 8, 0x67, 1)
        assertNull(Mp4PayloadDiagnostics.avcLengthSizeFromConfig(truncated))
    }

    @Test fun parsesEveryNalInAValidLengthPrefixedSample() {
        val sample = byteArrayOf(0, 0, 0, 2, 0x65, 1, 0, 0, 0, 2, 0x41, 1)
        val result = Mp4PayloadDiagnostics.inspectAvcPayload(sample, sample.size, 4)
        assertTrue(result.valid)
        assertEquals(2, result.count)
    }

    @Test fun rejectsTruncatedLengthPrefixedNalInsteadOfCountingIt() {
        val sample = byteArrayOf(0, 0, 0, 8, 0x65, 1)
        val result = Mp4PayloadDiagnostics.inspectAvcPayload(sample, sample.size, 4)
        assertFalse(result.valid)
        assertEquals(0, result.count)
    }

    @Test fun rejectsNalHeaderWithForbiddenZeroBitSet() {
        val sample = byteArrayOf(0, 0, 0, 2, 0xe5.toByte(), 1)
        assertFalse(Mp4PayloadDiagnostics.inspectAvcPayload(sample, sample.size, 4).valid)
    }

    @Test fun rejectsTruncatedAnnexBNalWithoutPayloadBytes() {
        val sample = byteArrayOf(0, 0, 1, 0x65)
        val result = Mp4PayloadDiagnostics.inspectAvcPayload(sample, sample.size, 4)
        assertFalse(result.valid)
        assertEquals(0, result.count)
    }

    @Test fun ignoresBytesBeyondTheActualSampleLength() {
        val buffer = byteArrayOf(0, 0, 0, 2, 0x65, 1, 0, 0, 0, 9, 0x65)
        val result = Mp4PayloadDiagnostics.inspectAvcPayload(buffer, 6, 4)
        assertTrue(result.valid)
        assertEquals(1, result.count)
    }

    @Test fun rejectsAValidSampleWhenItsDeclaredAvcLengthWidthDoesNotMatch() {
        val sample = byteArrayOf(0, 0, 0, 2, 0x65, 1)
        assertFalse(Mp4PayloadDiagnostics.inspectAvcPayload(sample, sample.size, 2).valid)
    }
}
