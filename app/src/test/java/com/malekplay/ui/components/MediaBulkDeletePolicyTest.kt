package com.malekplay.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBulkDeletePolicyTest {

    @Test
    fun duplicateUrisAreCollapsedWithoutChangingSelectionOrder() {
        assertEquals(
            listOf(
                "content://media/external/video/media/10",
                "content://media/external/audio/media/20"
            ),
            distinctMediaStoreDeleteUriStrings(
                listOf(
                    "content://media/external/video/media/10",
                    "content://media/external/audio/media/20",
                    "content://media/external/video/media/10"
                )
            )
        )
    }

    @Test
    fun onlyMediaStoreContentUrisAreAcceptedForDirectDeletion() {
        assertTrue(isMediaStoreDeleteUriString("content://media/external/video/media/10"))
        assertTrue(isMediaStoreDeleteUriString("content://media/external/audio/media/20"))

        assertFalse(isMediaStoreDeleteUriString("file:///storage/emulated/0/Movies/video.mp4"))
        assertFalse(isMediaStoreDeleteUriString("content://com.android.providers.media.documents/document/video%3A10"))
        assertFalse(isMediaStoreDeleteUriString("content://media"))
        assertFalse(isMediaStoreDeleteUriString("not-a-uri"))
    }

    @Test
    fun malformedEntriesDoNotPassMediaStoreValidation() {
        assertFalse(isMediaStoreDeleteUriString("content://media/external/video/media/10 with spaces"))
        assertFalse(isMediaStoreDeleteUriString("https://media/external/video/media/10"))
    }
}
