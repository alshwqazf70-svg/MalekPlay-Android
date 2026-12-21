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
}
