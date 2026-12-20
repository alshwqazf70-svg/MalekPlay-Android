package com.malekplay.player

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.malekplay.domain.model.MediaItem
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28, 29], manifest = Config.NONE)
class LocalSubtitleResolverQueryTest {
    private lateinit var app: Application
    private lateinit var provider: SubtitleProvider

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        provider = SubtitleProvider()
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    @Test
    fun lookupUsesRealFilenameAndOnlyTheVideoDirectory() {
        val match = LocalSubtitleResolver.findMatchingSubtitle(app, video())
        assertEquals(Uri.parse("content://media/external/file/12"), match?.uri)
        assertEquals("en", match?.language)
        val legacy = Build.VERSION.SDK_INT < 29
        if (legacy) {
            assertArrayEquals(arrayOf("/storage/emulated/0/Movies\\_100\\%/%", "/storage/emulated/0/Movies\\_100\\%/%/%"), provider.folderArgs)
            assertTrue(provider.folderSelection!!.contains("NOT LIKE"))
        } else {
            assertArrayEquals(arrayOf("Movies_100%/"), provider.folderArgs)
            assertEquals("relative_path = ?", provider.folderSelection)
        }
        assertTrue(provider.cursors.all { it.isClosed })
        assertEquals(legacy, provider.requestedData)
    }

    @Test
    @Config(sdk = [23, 28])
    fun deniedStoragePermissionDoesNotQueryOrBroadenAccess() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        assertNull(LocalSubtitleResolver.findMatchingSubtitle(app, video()))
        assertEquals(0, provider.queryCount)
    }

    @Test
    @Config(sdk = [23, 28])
    fun missingLegacyPathDoesNotQueryAllFiles() {
        provider.videoPath = null
        assertNull(LocalSubtitleResolver.findMatchingSubtitle(app, video()))
        assertEquals(1, provider.queryCount)
        assertNull(provider.folderSelection)
        assertTrue(provider.cursors.all { it.isClosed })
    }

    @Test
    @Config(sdk = [23, 28])
    fun documentGrantDoesNotAuthorizeSiblingLookup() {
        val document = video().copy(uri = Uri.parse("content://documents/video/10"))
        assertNull(LocalSubtitleResolver.findMatchingSubtitle(app, document))
        assertEquals(0, provider.queryCount)
    }

    @Test
    fun providerDenialReturnsNoMatch() {
        provider.denyFolder = true
        assertNull(LocalSubtitleResolver.findMatchingSubtitle(app, video()))
        assertTrue(provider.cursors.all { it.isClosed })
    }

    private fun video() = MediaItem(
        id = "10", uri = Uri.parse("content://media/external/video/media/10"),
        title = "Embedded metadata title", durationMs = 1000, sizeBytes = 1000,
        addedAtMs = 0, mimeType = "video/mp4", isVideo = true,
        folderPath = if (Build.VERSION.SDK_INT < 29) "bucket:42" else "Movies_100%",
        folderName = "Movies", artist = null, album = null, albumId = null,
        artistId = null, genre = null, width = 640, height = 360, bitrate = 1000
    )

    @Suppress("DEPRECATION")
    private class SubtitleProvider : ContentProvider() {
        var videoPath: String? = "/storage/emulated/0/Movies_100%/Movie.mp4"
        var denyFolder = false
        var queryCount = 0
        var requestedData = false
        var folderSelection: String? = null
        var folderArgs: Array<out String>? = null
        val cursors = mutableListOf<Cursor>()

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            queryCount++
            val columns = requireNotNull(projection)
            requestedData = requestedData || MediaStore.MediaColumns.DATA in columns
            val sourceRow = uri.pathSegments.last() == "10"
            if (!sourceRow) {
                folderSelection = selection
                folderArgs = selectionArgs
                if (denyFolder) throw SecurityException("No folder access")
            }
            val cursor = MatrixCursor(columns)
            cursors += cursor
            fun row(id: Long, name: String, path: String?) {
                cursor.addRow(columns.map { column ->
                    when (column) {
                        MediaStore.MediaColumns._ID -> id
                        MediaStore.MediaColumns.DISPLAY_NAME -> name
                        MediaStore.MediaColumns.DATA -> path
                        MediaStore.MediaColumns.RELATIVE_PATH -> "Movies_100%/"
                        else -> error("Unexpected column: $column")
                    }
                }.toTypedArray())
            }
            if (sourceRow) row(10, "Movie.mp4", videoPath) else {
                if (Build.VERSION.SDK_INT < 29) {
                    // Return a misleading row to verify the resolver also checks exact parents.
                    row(11, "Movie.srt", "/storage/emulated/0/Movies_100%/nested/Movie.srt")
                }
                row(12, "Movie.en.srt", "/storage/emulated/0/Movies_100%/Movie.en.srt")
                row(13, "Movie2.srt", "/storage/emulated/0/Movies_100%/Movie2.srt")
            }
            return cursor
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
