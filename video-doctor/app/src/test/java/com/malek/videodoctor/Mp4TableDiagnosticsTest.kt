package com.malek.videodoctor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp4TableDiagnosticsTest {
    @Test fun formatsMicrosecondTimestampWithoutLocaleDependentDigits() {
        assertEquals("42:29.647", Mp4TableDiagnostics.formatTime(2_549_647_000L))
        assertEquals("غير متاح", Mp4TableDiagnostics.formatTime(-1L))
    }

    @Test fun unpacksFourBitCompactSampleSizesHighNibbleFirst() {
        assertEquals(listOf(1L, 2L, 15L), Mp4TableDiagnostics.unpackCompactSizes(byteArrayOf(0x12, 0xf0.toByte()), 4, 3).toList())
    }

    @Test fun unpacksEightBitCompactSampleSizesAsUnsigned() {
        assertEquals(listOf(0L, 127L, 255L), Mp4TableDiagnostics.unpackCompactSizes(byteArrayOf(0, 127, 0xff.toByte()), 8, 3).toList())
    }

    @Test fun unpacksSixteenBitCompactSampleSizesBigEndian() {
        assertEquals(listOf(1L, 258L, 65535L), Mp4TableDiagnostics.unpackCompactSizes(byteArrayOf(0, 1, 1, 2, 0xff.toByte(), 0xff.toByte()), 16, 3).toList())
    }

    @Test fun rejectsUnsupportedCompactSampleSizeWidth() {
        var rejected = false
        try { Mp4TableDiagnostics.unpackCompactSizes(byteArrayOf(1), 12, 1) } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test fun rejectsCompactSampleSizeDataThatIsTooShort() {
        var rejected = false
        try { Mp4TableDiagnostics.unpackCompactSizes(byteArrayOf(0x12), 4, 3) } catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test fun acceptsValidStscSequenceAndDescriptionIndex() {
        val issues = Mp4TableDiagnostics.validateStscEntries(listOf(Triple(1L, 4L, 1L), Triple(3L, 2L, 2L)), 5L, 2L, 14L)
        assertTrue(issues.isEmpty())
    }

    @Test fun rejectsStscThatDoesNotStartAtFirstChunk() {
        val issues = Mp4TableDiagnostics.validateStscEntries(listOf(Triple(2L, 4L, 1L)), 5L, 1L, 20L)
        assertTrue(issues.any { it.contains("first_chunk") })
    }

    @Test fun rejectsStscWithInvalidDescriptionIndexAndZeroSamplesPerChunk() {
        val issues = Mp4TableDiagnostics.validateStscEntries(listOf(Triple(1L, 0L, 2L)), 5L, 1L, 0L)
        assertTrue(issues.any { it.contains("samples_per_chunk") })
        assertTrue(issues.any { it.contains("sample_description_index") })
    }

    @Test fun rejectsStscEntriesOutsideChunkRangeOrOutOfOrder() {
        val issues = Mp4TableDiagnostics.validateStscEntries(listOf(Triple(1L, 2L, 1L), Triple(7L, 2L, 1L), Triple(6L, 2L, 1L)), 5L, 1L, 10L)
        assertTrue(issues.any { it.contains("خارج عدد chunks") })
        assertTrue(issues.any { it.contains("غير متزايد") })
    }
}
