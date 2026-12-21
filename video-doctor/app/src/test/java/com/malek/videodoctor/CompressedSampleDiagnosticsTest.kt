package com.malek.videodoctor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressedSampleDiagnosticsTest {
    @Test fun parsesSingleIdrNalWithFourByteLength() {
        val data = byteArrayOf(0, 0, 0, 2, 0x65, 0x01)
        val r = CompressedSampleDiagnostics.parseAvcSample(data, 4)
        assertTrue(r.parsed)
        assertEquals(1, r.count)
        assertEquals(1, r.idr)
        assertEquals(1, r.vcl)
    }

    @Test fun parserIgnoresUnusedBufferCapacityAfterCurrentSample() {
        val buffer = byteArrayOf(0, 0, 0, 2, 0x65, 0x01, 0, 0, 0, 8, 0x00)
        val result = CompressedSampleDiagnostics.parseAvcSampleAuto(buffer, 6, 4)
        assertTrue(result.parsed)
        assertEquals(1, result.count)
        assertEquals(1, result.idr)
    }

    @Test fun annexBParserIgnoresUnusedBufferCapacityAfterCurrentSample() {
        val buffer = byteArrayOf(0, 0, 1, 0x65, 0x01, 0, 0, 0, 8, 0x00)
        val result = CompressedSampleDiagnostics.parseAvcSampleAuto(buffer, 5, 4)
        assertTrue(result.parsed)
        assertEquals(1, result.count)
        assertEquals(1, result.idr)
    }

    @Test fun rejectsSampleLengthOutsideBufferCapacity() {
        val result = CompressedSampleDiagnostics.parseAvcSampleAuto(byteArrayOf(0, 0, 1), 4, 4)
        assertFalse(result.parsed)
    }

    @Test fun parsesSpsAndPpsNals() {
        val data = byteArrayOf(0, 0, 0, 2, 0x67, 0x01, 0, 0, 0, 2, 0x68, 0x01)
        val r = CompressedSampleDiagnostics.parseAvcSample(data, 4)
        assertTrue(r.parsed)
        assertEquals(2, r.count)
        assertEquals(1, r.sps)
        assertEquals(1, r.pps)
    }

    @Test fun rejectsTruncatedNalLength() {
        val data = byteArrayOf(0, 0, 0, 8, 0x65, 0x01)
        val r = CompressedSampleDiagnostics.parseAvcSample(data, 4)
        assertFalse(r.parsed)
    }

    @Test fun rejectsInvalidNalType() {
        val data = byteArrayOf(0, 0, 0, 1, 0x00)
        val r = CompressedSampleDiagnostics.parseAvcSample(data, 4)
        assertFalse(r.parsed)
    }

    @Test fun supportsTwoByteNalLengths() {
        val data = byteArrayOf(0, 2, 0x65, 0x01)
        val r = CompressedSampleDiagnostics.parseAvcSample(data, 2)
        assertTrue(r.parsed)
        assertEquals(1, r.idr)
    }

    @Test fun parsesAnnexBAccessUnitWithThreeAndFourByteStartCodes() {
        val data = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x01,
            0, 0, 1, 0x68, 0x01,
            0, 0, 0, 1, 0x65, 0x01
        )
        val r = CompressedSampleDiagnostics.parseAvcSampleAuto(data, 4)
        assertTrue(r.parsed)
        assertEquals(3, r.count)
        assertEquals(1, r.sps)
        assertEquals(1, r.pps)
        assertEquals(1, r.idr)
    }

    @Test fun doesNotInventNalCountsWhenAnnexBIsMalformed() {
        val data = byteArrayOf(0, 0, 1, 0x00, 0x01)
        val r = CompressedSampleDiagnostics.parseAvcSampleAuto(data, 4)
        assertFalse(r.parsed)
        assertEquals(0, r.count)
        assertEquals(0, r.idr)
    }

    @Test fun parsesAvcDecoderConfigurationRecordSpsPpsAndLengthSize() {
        val avcc = byteArrayOf(1, 100, 0, 31, 0xff.toByte(), 0xe1.toByte(),
            0, 2, 0x67, 1, 1, 0, 2, 0x68, 1)
        val r = CompressedSampleDiagnostics.parseAvcConfigBytes(avcc, null)
        assertTrue(r.parsed)
        assertEquals(4, r.lengthSize)
        assertEquals(1, r.sps)
        assertEquals(1, r.pps)
    }

    @Test fun parsesAnnexBCodecSpecificData() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1)
        val pps = byteArrayOf(0, 0, 1, 0x68, 1)
        val r = CompressedSampleDiagnostics.parseAvcConfigBytes(sps, pps)
        assertTrue(r.parsed)
        assertEquals(1, r.sps)
        assertEquals(1, r.pps)
    }
}
