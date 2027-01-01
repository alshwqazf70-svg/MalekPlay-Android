package com.malekplay.core.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** Covers the `shortCodec` labels shown in the playback info panel. */
class DecoderCodecLabelTest {
    /**
     * "audio/eac3" also contains "ac3", so an AC-3 check placed first used to
     * label every E-AC-3 stream as plain AC-3 and leave the E-AC-3 branch dead.
     */
    @Test
    fun eac3IsNotReportedAsAc3() {
        assertEquals("E-AC-3", DecoderInfo.shortCodec("audio/eac3"))
        assertEquals("AC-3", DecoderInfo.shortCodec("audio/ac3"))
    }

    @Test
    fun commonCodecMimeTypesKeepTheirShortLabels() {
        assertEquals("H.264", DecoderInfo.shortCodec("video/avc"))
        assertEquals("HEVC", DecoderInfo.shortCodec("video/hevc"))
        assertEquals("AV1", DecoderInfo.shortCodec("video/av01"))
        assertEquals("VP9", DecoderInfo.shortCodec("video/x-vnd.on2.vp9"))
        assertEquals("AAC", DecoderInfo.shortCodec("audio/mp4a-latm"))
        assertEquals("Opus", DecoderInfo.shortCodec("audio/opus"))
        assertEquals("FLAC", DecoderInfo.shortCodec("audio/flac"))
        assertEquals("MP3", DecoderInfo.shortCodec("audio/mpeg"))
    }

    @Test
    fun mpegVideoIsNotLabelledAsMp3() {
        assertEquals("MPEG", DecoderInfo.shortCodec("video/mpeg"))
    }

    @Test
    fun unknownAndMissingMimeTypesStayExplicit() {
        assertEquals("—", DecoderInfo.shortCodec(null))
        assertEquals("—", DecoderInfo.shortCodec("  "))
        // Unrecognised types fall back to the raw subtype, uppercased.
        assertEquals("VND.EXAMPLE", DecoderInfo.shortCodec("video/vnd.example"))
    }
}
