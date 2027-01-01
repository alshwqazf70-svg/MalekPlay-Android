package com.malekplay.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class MediaItemFactoryTest {

    @Test
    fun trustworthyProviderMimeOverridesMisleadingExtension() {
        assertEquals(
            "video/mp4",
            guessMimeType(Uri.parse("content://provider/media/movie.mkv"), "video/mp4")
        )
    }

    @Test
    fun knownExtensionIsUsedWhenProviderMimeIsGeneric() {
        assertEquals(
            "video/webm",
            guessMimeType(Uri.parse("content://provider/media/clip.webm"), "application/octet-stream")
        )
    }

    @Test
    fun extensionDetectionIgnoresQueryParameters() {
        assertEquals(
            "video/mp4",
            guessMimeType(Uri.parse("https://cdn.example.test/video.mp4?token=private&quality=low"))
        )
    }

    @Test
    fun audioProviderMimeAndAudioExtensionsRemainSupported() {
        assertEquals(
            "audio/mpeg",
            guessMimeType(Uri.parse("content://provider/item.bin"), "audio/mpeg")
        )
        assertEquals(
            "audio/flac",
            guessMimeType(Uri.parse("content://provider/music.flac"))
        )
    }

    @Test
    fun m4aUsesMp4AudioContainerMimeRatherThanRawAac() {
        assertEquals("audio/mp4", guessMimeType(Uri.parse("content://provider/music/track.m4a")))
    }

    @Test
    fun dashManifestProviderMimeIsPreserved() {
        assertEquals(
            "application/dash+xml",
            guessMimeType(Uri.parse("content://provider/stream.bin"), "application/dash+xml")
        )
    }

    @Test
    fun midiAndAsfAreNotClaimedAsPlayableContainers() {
        // No MIDI extractor/synthesizer and no ASF extractor ship with the player,
        // so guessing these types only produced an unsupported-format failure.
        assertNull(guessMimeType(Uri.parse("content://provider/music/song.mid")))
        assertNull(guessMimeType(Uri.parse("content://provider/music/song.midi")))
        assertNull(guessMimeType(Uri.parse("content://provider/video/clip.wmv")))
    }

    @Test
    fun unsupportedOrMissingMetadataDoesNotInventMimeType() {
        assertNull(guessMimeType(Uri.parse("content://provider/media/unknown")))
        assertNull(guessMimeType(Uri.parse("https://cdn.example.test/stream?token=private")))
    }
}
