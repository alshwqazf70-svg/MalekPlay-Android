package com.malekplay.data.deletion

import android.Manifest
import android.app.Application
import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.MediaStore
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.malekplay.data.local.ExternalPlaybackProgressStore
import com.malekplay.data.local.MalekPlayDatabase
import com.malekplay.data.local.entity.FavouriteEntity
import com.malekplay.data.local.entity.HistoryEntity
import com.malekplay.data.local.entity.MediaItemEntity
import com.malekplay.data.local.entity.PlaylistEntity
import com.malekplay.data.local.entity.PlaylistItemEntity
import com.malekplay.data.preferences.SettingsRepository
import com.malekplay.data.repository.MediaRepository
import com.malekplay.data.scanner.MediaStoreScanner
import com.malekplay.domain.model.MediaItem
import com.malekplay.player.ActivePlaybackDeletionBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class MediaDeletionCoordinatorTest {

    private lateinit var context: Context
    private lateinit var tempRoot: File
    private lateinit var database: MalekPlayDatabase
    private lateinit var mediaRepository: MediaRepository
    private lateinit var fakeMediaProvider: RealisticFakeMediaProvider
    private lateinit var fakeSafProvider: RealisticExternalDocumentsProvider
    private lateinit var playbackBridge: ActivePlaybackDeletionBridge

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(context as Application)
            .grantPermissions(Manifest.permission.MANAGE_DOCUMENTS)
        tempRoot = Files.createTempDirectory("malekplay-deletion-test").toFile()

        fakeMediaProvider = RealisticFakeMediaProvider()
        fakeMediaProvider.attachInfo(
            context,
            ProviderInfo().apply {
                authority = MediaStore.AUTHORITY
                exported = true
                grantUriPermissions = true
            }
        )
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, fakeMediaProvider)

        fakeSafProvider = RealisticExternalDocumentsProvider()
        fakeSafProvider.attachInfo(
            context,
            ProviderInfo().apply {
                authority = EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            }
        )
        ShadowContentResolver.registerProviderInternal(
            EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
            fakeSafProvider
        )

        database = Room.inMemoryDatabaseBuilder(context, MalekPlayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mediaRepository = MediaRepository(
            mediaDao = database.mediaDao(),
            userDataDao = database.userDataDao(),
            scanner = MediaStoreScanner(context),
            externalProgressStore = ExternalPlaybackProgressStore(context),
            settingsRepository = sharedSettingsRepository(context)
        )
        playbackBridge = ActivePlaybackDeletionBridge()
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) {
            database.close()
        }
        if (::tempRoot.isInitialized) {
            restoreWritableRecursively(tempRoot)
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun unreadableLiveMediaStoreRowIsNeverMistakenForPhysicalDeletion() {
        val inaccessibleButStillIndexed = TargetVerificationState(
            originalFileExistsOnDisk = false,
            currentMediaStoreFileExistsOnDisk = false,
            trashedSiblingExistsOnDisk = false,
            mediaStoreRowExists = true,
            isTrashedInMediaStore = false,
            currentMediaStoreDataPath = "/storage/emulated/0/Download/Track.mp3",
            streamStillOpenable = false
        )

        assertFalse(
            "A live row with a denied stream must remain a failed deletion, not fake success",
            inaccessibleButStillIndexed.isPermanentlyDeleted("/storage/emulated/0/Download/Track.mp3")
        )
        assertTrue(
            "Only after the row and stream are both gone may the item be confirmed deleted",
            inaccessibleButStillIndexed.copy(mediaStoreRowExists = false)
                .isPermanentlyDeleted("/storage/emulated/0/Download/Track.mp3")
        )
    }

    @Test
    fun volumeExtractionPassThroughNormalizationAndSafBoundariesAreExact() {
        assertEquals(
            "external_primary",
            MediaStoreDeletionSupport.extractVolumeNameFromPath("/storage/emulated/0/Movies/Inception.mp4")
        )
        assertEquals(
            "external_primary",
            MediaStoreDeletionSupport.extractVolumeNameFromPath(
                "/mnt/pass_through/0/emulated/0/Music/track.mp3"
            )
        )
        assertEquals(
            "34a1-9b02",
            MediaStoreDeletionSupport.extractVolumeNameFromPath("/storage/34A1-9B02/Movies/Avatar.mkv")
        )
        assertEquals(
            "34a1-9b02",
            MediaStoreDeletionSupport.extractVolumeNameFromPath(
                "/mnt/media_rw/34A1-9B02/Music/song.flac"
            )
        )

        val sdVideoUri = MediaStoreDeletionSupport.buildVolumeAwareMediaStoreUri(
            originalUri = Uri.parse("content://media/external/video/media/77"),
            volumeName = "34A1-9B02",
            mediaId = 77L,
            isVideo = true
        )
        assertEquals("content://media/34a1-9b02/video/media/77", sdVideoUri.toString())

        val primaryAudioUri = MediaStoreDeletionSupport.buildVolumeAwareMediaStoreUri(
            originalUri = Uri.parse("content://media/external/audio/media/88"),
            volumeName = "external",
            mediaId = 88L,
            isVideo = false
        )
        assertEquals("content://media/external_primary/audio/media/88", primaryAudioUri.toString())

        assertEquals(
            listOf("primary:Movies/Sub/clip.mp4"),
            MediaStoreDeletionSupport.candidateExternalStorageDocumentIds(
                "/mnt/pass_through/0/emulated/0/Movies/Sub/clip.mp4"
            )
        )
        val sdDocIds = MediaStoreDeletionSupport.candidateExternalStorageDocumentIds(
            "/storage/34A1-9B02/Music/oud.mp3"
        )
        assertTrue(sdDocIds.contains("34A1-9B02:Music/oud.mp3"))
        assertTrue(sdDocIds.contains("34a1-9b02:Music/oud.mp3"))

        assertTrue(
            MediaStoreDeletionSupport.isDocumentInsideTree(
                "primary:Music",
                "primary:Music/Arabic/song.mp3"
            )
        )
        assertFalse(
            MediaStoreDeletionSupport.isDocumentInsideTree(
                "primary:Music",
                "primary:Musical/song.mp3"
            )
        )
        assertTrue(
            MediaStoreDeletionSupport.isDocumentInsideTree(
                "34A1-9B02:",
                "34a1-9b02:Movies/film.mp4"
            )
        )
    }

    @Test
    fun singleDeleteRefusesFalseSuccessWhenMediaProviderDropsRowWithoutDeletingDiskFile() = runBlocking {
        withTimeout(15_000L) {
        // Reproduces the exact single-delete bug: MediaProvider deletes the SQLite row (`qb.delete`)
        // while `deleteIfAllowed` fails to unlink the physical file on storage, and user declines SAF.
        val lockedDir = File(tempRoot, "sd_movies").apply { mkdirs() }
        val movieFile = File(lockedDir, "GhostMovie.mp4").apply { writeBytes(ByteArray(2048) { 7 }) }
        lockedDir.setWritable(false) // Simulates FUSE/SD-card unlink block from app UID

        val item = seedMediaItem(
            id = 101L,
            isVideo = true,
            title = "GhostMovie.mp4",
            file = movieFile,
            volumeName = "34a1-9b02",
            relativePath = "Movies/"
        )
        fakeMediaProvider.deleteBehavior = FakeDeleteBehavior.DROP_DB_ROW_KEEP_FILE_ON_DISK

        val harness = TestRequestHarness(context, fakeMediaProvider)
        val coordinator = MediaDeletionCoordinator(
            appContext = context,
            mediaRepository = mediaRepository,
            activePlaybackBridge = playbackBridge,
            requestFactory = harness.requestFactory,
            dialogBridgeOverride = harness.buildDialogBridge(
                approveIntentSenders = true,
                safTreeToGrant = null // User cancels / does not grant SAF folder
            )
        )

        val result = coordinator.deleteMedia(listOf(item))

        // Must NOT lie that the file was deleted while `movieFile.exists()` is still true!
        assertTrue(movieFile.exists())
        assertEquals(0, result.deletedCount)
        assertEquals(1, result.failedCount)
        assertFalse(result.allDeleted)
        assertNotNull(result.userMessageAr)
        assertTrue(result.userMessageAr!!.contains("تعذّر"))
        }
    }

    @Test
    fun stubbornSdCardGhostFileIsPermanentlyUnlinkedViaSafFallbackAndPurgedFromRoom() = runBlocking {
        withTimeout(15_000L) {
        val sdMoviesDir = File(tempRoot, "sd_34A1_Movies").apply { mkdirs() }
        val movieFile = File(sdMoviesDir, "PermanentDelete.mp4").apply {
            writeBytes(ByteArray(4096) { 0x2A })
        }
        sdMoviesDir.setWritable(false) // App cannot directly `File.delete()` without SAF provider

        val item = seedMediaItem(
            id = 102L,
            isVideo = true,
            title = "PermanentDelete.mp4",
            file = movieFile,
            volumeName = "34a1-9b02",
            relativePath = "Movies/"
        )
        fakeSafProvider.registerVolumeRoot("34A1-9B02", "Movies", sdMoviesDir)
        fakeMediaProvider.deleteBehavior = FakeDeleteBehavior.DROP_DB_ROW_KEEP_FILE_ON_DISK

        val grantedTreeUri = DocumentsContract.buildTreeDocumentUri(
            EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
            "34A1-9B02:Movies"
        )
        val harness = TestRequestHarness(context, fakeMediaProvider)
        val coordinator = MediaDeletionCoordinator(
            appContext = context,
            mediaRepository = mediaRepository,
            activePlaybackBridge = playbackBridge,
            requestFactory = harness.requestFactory,
            dialogBridgeOverride = harness.buildDialogBridge(
                approveIntentSenders = true,
                safTreeToGrant = grantedTreeUri
            )
        )

        val result = coordinator.deleteMedia(listOf(item))

        assertEquals(1, result.deletedCount)
        assertEquals(0, result.failedCount)
        assertTrue(result.allDeleted)
        assertFalse("Physical file must be unlinked from storage", movieFile.exists())
        assertTrue(database.mediaDao().getMediaList(listOf(item.id)).isEmpty())
        assertFalse(database.userDataDao().observeFavouriteIds().first().contains(item.id))
        assertTrue(database.playlistDao().getPlaylistMediaIds("pl-1").isEmpty())
        }
    }

    @Test
    fun cancellingLaterBulkBatchDoesNotTriggerWriteOrSafFallbackDialogs() = runBlocking {
        withTimeout(15_000L) {
            val primaryDir = File(tempRoot, "cancel_primary").apply { mkdirs() }
            val sdDir = File(tempRoot, "cancel_sd").apply { mkdirs() }
            val firstFile = File(primaryDir, "Accepted.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val secondFile = File(sdDir, "Declined.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            primaryDir.setWritable(false)
            sdDir.setWritable(false)

            val first = seedMediaItem(501L, false, firstFile.name, firstFile, "external_primary", "Music/")
            val second = seedMediaItem(502L, true, secondFile.name, secondFile, "34a1-9b02", "Movies/")
            fakeMediaProvider.deleteBehavior = FakeDeleteBehavior.STANDARD_UNLINK_AND_DELETE_ROW

            val harness = TestRequestHarness(context, fakeMediaProvider)
            var requestCount = 0
            var safPromptCount = 0
            val bridge = object : MediaDeletionDialogBridge {
                override suspend fun launchIntentSender(intentSender: IntentSender): Boolean {
                    requestCount++
                    if (requestCount == 1) {
                        harness.approveIntentSender(intentSender)
                        return true
                    }
                    return false // User declines the second volume/type batch.
                }
                override suspend fun requestWriteStoragePermission(): Boolean = true
                override suspend fun requestSafDocumentTree(initialUri: Uri?): Uri? {
                    safPromptCount++
                    return null
                }
                override fun hasWriteStoragePermission(): Boolean = true
                override suspend fun notifySafFallbackPrompt() = Unit
            }
            val coordinator = MediaDeletionCoordinator(
                appContext = context,
                mediaRepository = mediaRepository,
                activePlaybackBridge = playbackBridge,
                requestFactory = harness.requestFactory,
                dialogBridgeOverride = bridge
            )

            val result = coordinator.deleteMedia(listOf(first, second))

            assertEquals(2, requestCount)
            assertEquals("No extra SAF prompt after explicit cancellation", 0, safPromptCount)
            assertEquals(1, result.deletedCount)
            assertEquals(1, result.failedCount)
            assertFalse(firstFile.exists())
            assertTrue("The declined item must remain untouched", secondFile.exists())
        }
    }

    @Test
    fun bulkDeleteOemRecycleBinIsTrashedEscalatesViaCreateWriteRequestAndUnlinksAllFiles() = runBlocking {
        withTimeout(15_000L) {
        // Reproduces the exact OEM bulk-delete bug:
        // 1. `createDeleteRequest` sets `IS_TRASHED = 1` and renames files to `.trashed-<ts>-<name>`.
        // 2. Single-ID URI queries (`AUDIO_MEDIA_ID`) have `matchTrashed = MATCH_INCLUDE`, so old
        //    `MediaBulkDeleteBar` saw `moveToFirst() == true` for all 3 files and reported 0 deleted!
        // 3. Unprivileged `resolver.delete` is blocked until `createWriteRequest` grants write access.
        val musicDir = File(tempRoot, "oem_music").apply { mkdirs() }
        val files = (1..3).map { idx ->
            File(musicDir, "Song_$idx.mp3").apply { writeBytes(ByteArray(1024) { idx.toByte() }) }
        }
        musicDir.setWritable(false)

        val items = files.mapIndexed { idx, file ->
            seedMediaItem(
                id = 200L + idx,
                isVideo = false,
                title = file.name,
                file = file,
                volumeName = "external_primary",
                relativePath = "Music/"
            )
        }
        fakeMediaProvider.deleteBehavior = FakeDeleteBehavior.OEM_MOVE_TO_TRASH_REQUIRE_WRITE_GRANT

        val harness = TestRequestHarness(context, fakeMediaProvider)
        val coordinator = MediaDeletionCoordinator(
            appContext = context,
            mediaRepository = mediaRepository,
            activePlaybackBridge = playbackBridge,
            requestFactory = harness.requestFactory,
            dialogBridgeOverride = harness.buildDialogBridge(
                approveIntentSenders = true,
                safTreeToGrant = null
            )
        )

        val result = coordinator.deleteMedia(items)

        assertEquals(3, result.deletedCount)
        assertEquals(0, result.failedCount)
        assertTrue(result.allDeleted)
        assertTrue("createWriteRequest escalation must have been invoked", harness.writeRequestCalls.get() >= 1)

        // Verify neither original files nor `.trashed-*` siblings exist on disk!
        restoreWritableRecursively(musicDir)
        val remainingFiles = musicDir.listFiles().orEmpty().toList()
        assertTrue("Directory must be completely empty, found: $remainingFiles", remainingFiles.isEmpty())
        assertEquals("تم حذف 3 ملفات نهائياً من الجهاز", result.userMessageAr)
        }
    }

    @Test
    fun bulkDeleteHandlesCrossVolumeMixedAudioVideoAndStaleUriWithoutAbortingBatch() = runBlocking {
        withTimeout(15_000L) {
        // Verifies:
        // 1. SD-card items receive volume-accurate `content://media/34a1-9b02/...` URIs so
        //    `MediaProvider.checkAccess` (`resolveVolumeName == extractVolumeName`) succeeds!
        // 2. Mixed audio + video and cross-volume items are grouped into clean PermissionActivity batches.
        // 3. A stale URI (already gone from MediaStore & disk) does NOT blow up the batch with
        //    `IllegalArgumentException("Invalid Uri")`.
        val primaryDir = File(tempRoot, "primary_mix").apply { mkdirs() }
        val sdDir = File(tempRoot, "sd_mix").apply { mkdirs() }
        val primaryVideoFile = File(primaryDir, "Clip1.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val primaryAudioFile = File(primaryDir, "Track1.mp3").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val sdVideoFile = File(sdDir, "SdMovie.mkv").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        primaryDir.setWritable(false)
        sdDir.setWritable(false)

        val itemPrimaryVideo = seedMediaItem(301L, true, "Clip1.mp4", primaryVideoFile, "external_primary", "Movies/")
        val itemPrimaryAudio = seedMediaItem(302L, false, "Track1.mp3", primaryAudioFile, "external_primary", "Music/")
        val itemSdVideo = seedMediaItem(303L, true, "SdMovie.mkv", sdVideoFile, "34a1-9b02", "Movies/")

        // Item 304 is stale: present in UI selection snapshot, but already gone from MediaStore & disk.
        val staleUri = Uri.parse("content://media/external/video/media/304")
        val itemStale = MediaItem(
            id = staleUri.toString(),
            title = "AlreadyGone.mp4",
            uri = staleUri,
            mimeType = "video/mp4",
            sizeBytes = 500L,
            durationMs = 5_000L,
            addedAtMs = 1L,
            isVideo = true,
            folderPath = "Movies",
            folderName = "Movies",
            artist = null,
            album = null,
            albumId = null,
            artistId = null,
            genre = null,
            width = 1280,
            height = 720,
            bitrate = 1000L
        )

        fakeMediaProvider.enforceStrictVolumeCheck = true
        fakeMediaProvider.deleteBehavior = FakeDeleteBehavior.STANDARD_UNLINK_AND_DELETE_ROW

        val harness = TestRequestHarness(context, fakeMediaProvider)
        val coordinator = MediaDeletionCoordinator(
            appContext = context,
            mediaRepository = mediaRepository,
            activePlaybackBridge = playbackBridge,
            requestFactory = harness.requestFactory,
            dialogBridgeOverride = harness.buildDialogBridge(
                approveIntentSenders = true,
                safTreeToGrant = null
            )
        )

        // Include a duplicate entry as well to verify deduplication never aborts batch deletion.
        val result = coordinator.deleteMedia(
            listOf(itemPrimaryVideo, itemPrimaryAudio, itemSdVideo, itemStale, itemPrimaryVideo)
        )

        assertEquals(4, result.requestedCount)
        assertEquals(4, result.deletedCount)
        assertEquals(0, result.failedCount)
        assertTrue(result.allDeleted)
        assertFalse(primaryVideoFile.exists())
        assertFalse(primaryAudioFile.exists())
        assertFalse(sdVideoFile.exists())
        }
    }

    @Test
    fun activePlaybackDeletionBridgeStopsSingleItemAndPrunesMatchingQueueItems() = runBlocking {
        withTimeout(15_000L) {
        val bridge = ActivePlaybackDeletionBridge()

        // Case 1: Single playing item with synthetic `external` URI while deletion uses volume URI.
        val singleQueue = mutableListOf(
            Media3Item.Builder()
                .setMediaId("content://media/external/video/media/555")
                .setUri("content://media/external/video/media/555")
                .build()
        )
        var stopped = false
        val singlePlayer = createFakePlayer(
            queue = singleQueue,
            onStop = { stopped = true }
        )
        bridge.attach(singlePlayer, null)
        bridge.releaseBeforeDelete(
            targetUris = setOf(Uri.parse("content://media/external_primary/video/media/555")),
            targetMediaIds = emptySet()
        )
        assertTrue(stopped)
        assertTrue(singleQueue.isEmpty())

        // Case 2: Multi-track audio queue removes only the deleted track and preserves the rest.
        val multiQueue = mutableListOf(
            Media3Item.Builder()
                .setMediaId("content://media/external/audio/media/10")
                .setUri("content://media/external/audio/media/10")
                .build(),
            Media3Item.Builder()
                .setMediaId("content://media/external/audio/media/20")
                .setUri("content://media/external/audio/media/20")
                .build(),
            Media3Item.Builder()
                .setMediaId("content://media/external/audio/media/30")
                .setUri("content://media/external/audio/media/30")
                .build()
        )
        val multiPlayer = createFakePlayer(queue = multiQueue, onStop = {})
        bridge.attach(multiPlayer, null)
        bridge.releaseBeforeDelete(
            targetUris = setOf(Uri.parse("content://media/external/audio/media/20")),
            targetMediaIds = setOf("content://media/external/audio/media/20")
        )
        assertEquals(
            listOf(
                "content://media/external/audio/media/10",
                "content://media/external/audio/media/30"
            ),
            multiQueue.map { it.mediaId }
        )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun api28LegacyDeletionRequestsWriteStoragePermissionAndVerifiesPhysicalUnlink() = runBlocking {
        withTimeout(15_000L) {
        val dir = File(tempRoot, "api28_videos").apply { mkdirs() }
        val videoFile = File(dir, "LegacyClip.mp4").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val item = seedMediaItem(401L, true, "LegacyClip.mp4", videoFile, "external_primary", "Movies/")
        fakeMediaProvider.rows[401L]?.writeGrantedToCaller = true

        var permissionRequested = false
        val harness = TestRequestHarness(context, fakeMediaProvider)
        val bridge = object : MediaDeletionDialogBridge {
            private var granted = false
            override suspend fun launchIntentSender(intentSender: IntentSender): Boolean = false
            override suspend fun requestWriteStoragePermission(): Boolean {
                permissionRequested = true
                granted = true
                return true
            }
            override suspend fun requestSafDocumentTree(initialUri: Uri?): Uri? = null
            override fun hasWriteStoragePermission(): Boolean = granted
            override suspend fun notifySafFallbackPrompt() = Unit
        }
        val coordinator = MediaDeletionCoordinator(
            appContext = context,
            mediaRepository = mediaRepository,
            activePlaybackBridge = playbackBridge,
            requestFactory = harness.requestFactory,
            dialogBridgeOverride = bridge
        )

        val result = coordinator.deleteMedia(listOf(item))

        assertTrue(permissionRequested)
        assertEquals(1, result.deletedCount)
        assertFalse(videoFile.exists())
        }
    }


    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun api29Android10AudioDeletionUsesVolumeAwareUriAndVerifiesPhysicalUnlink() = runBlocking {
        withTimeout(15_000L) {
            val dir = File(tempRoot, "api29_downloads").apply { mkdirs() }
            val audioFile = File(dir, "Android10Track.mp3").apply {
                writeBytes(byteArrayOf(1, 3, 5, 7, 9))
            }
            val item = seedMediaItem(
                id = 402L,
                isVideo = false,
                title = "Android10Track.mp3",
                file = audioFile,
                volumeName = "external_primary",
                relativePath = "Download/"
            )
            fakeMediaProvider.recoverableConsentRequired = true
            fakeMediaProvider.enforceStrictVolumeCheck = true
            dir.setWritable(false)

            val harness = TestRequestHarness(context, fakeMediaProvider)
            var consentRequested = false
            val bridge = object : MediaDeletionDialogBridge {
                override suspend fun launchIntentSender(intentSender: IntentSender): Boolean {
                    consentRequested = true
                    fakeMediaProvider.rows[402L]?.writeGrantedToCaller = true
                    return true
                }
                override suspend fun requestWriteStoragePermission(): Boolean = false
                override suspend fun requestSafDocumentTree(initialUri: Uri?): Uri? = null
                override fun hasWriteStoragePermission(): Boolean = true
                override suspend fun notifySafFallbackPrompt() = Unit
            }
            val coordinator = MediaDeletionCoordinator(
                appContext = context,
                mediaRepository = mediaRepository,
                activePlaybackBridge = playbackBridge,
                requestFactory = harness.requestFactory,
                dialogBridgeOverride = bridge
            )

            val result = coordinator.deleteMedia(listOf(item))

            assertTrue("Android 10 must request RecoverableSecurityException consent", consentRequested)
            assertEquals("Android 10 must confirm the physical audio file was unlinked", 1, result.deletedCount)
            assertFalse("The MP3 must no longer exist on disk", audioFile.exists())
            assertFalse("The MediaStore row must be gone", fakeMediaProvider.rows.containsKey(402L))
        }
    }

    private suspend fun seedMediaItem(
        id: Long,
        isVideo: Boolean,
        title: String,
        file: File,
        volumeName: String,
        relativePath: String
    ): MediaItem {
        val syntheticUri = Uri.parse(
            "content://media/external/${if (isVideo) "video" else "audio"}/media/$id"
        )
        fakeMediaProvider.insertRow(
            FakeMediaRow(
                id = id,
                isVideo = isVideo,
                displayName = title,
                dataPath = file.absolutePath,
                volumeName = volumeName,
                relativePath = relativePath,
                isTrashed = false
            )
        )
        val mediaId = syntheticUri.toString()
        database.mediaDao().upsertMedia(
            listOf(
                MediaItemEntity(
                    mediaId = mediaId,
                    title = title,
                    uri = mediaId,
                    mimeType = if (isVideo) "video/mp4" else "audio/mpeg",
                    sizeBytes = file.length(),
                    durationMs = 120_000L,
                    addedAtMs = System.currentTimeMillis(),
                    isVideo = isVideo,
                    folderPath = relativePath.trimEnd('/'),
                    folderName = relativePath.trim('/').substringAfterLast('/'),
                    artist = null,
                    album = null,
                    albumId = null,
                    artistId = null,
                    genre = null,
                    width = if (isVideo) 1920 else 0,
                    height = if (isVideo) 1080 else 0,
                    bitrate = 256_000L
                )
            )
        )
        database.userDataDao().addFavourite(FavouriteEntity(mediaId = mediaId, addedAtMs = 1L))
        database.userDataDao().recordHistoryPlay(mediaId = mediaId, playedAtMs = 2L)
        database.playlistDao().upsertPlaylist(PlaylistEntity(playlistId = "pl-1", name = "Test"))
        database.playlistDao().upsertItems(
            listOf(PlaylistItemEntity(playlistId = "pl-1", mediaId = mediaId, position = 0))
        )

        return MediaItem(
            id = mediaId,
            title = title,
            uri = syntheticUri,
            mimeType = if (isVideo) "video/mp4" else "audio/mpeg",
            sizeBytes = file.length(),
            durationMs = 120_000L,
            addedAtMs = System.currentTimeMillis(),
            isVideo = isVideo,
            folderPath = relativePath.trimEnd('/'),
            folderName = relativePath.trim('/').substringAfterLast('/'),
            artist = null,
            album = null,
            albumId = null,
            artistId = null,
            genre = null,
            width = if (isVideo) 1920 else 0,
            height = if (isVideo) 1080 else 0,
            bitrate = 256_000L
        )
    }

    private fun createFakePlayer(
        queue: MutableList<Media3Item>,
        onStop: () -> Unit
    ): Player {
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getMediaItemCount" -> queue.size
                "getMediaItemAt" -> queue[args[0] as Int]
                "getCurrentMediaItemIndex" -> 0
                "removeMediaItem" -> {
                    queue.removeAt(args[0] as Int)
                    null
                }
                "clearMediaItems" -> {
                    queue.clear()
                    null
                }
                "stop" -> {
                    onStop()
                    null
                }
                "pause" -> null
                "equals" -> false
                "hashCode" -> System.identityHashCode(queue)
                "toString" -> "FakePlayer(${queue.size})"
                else -> defaultPrimitiveValue(method.returnType)
            }
        } as Player
    }

    private fun defaultPrimitiveValue(returnType: Class<*>): Any? = when (returnType) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun restoreWritableRecursively(file: File) {
        if (!file.exists()) return
        file.setWritable(true)
        if (file.isDirectory) {
            file.listFiles()?.forEach(::restoreWritableRecursively)
        }
    }

    companion object {
        @Volatile
        private var cachedSettingsRepo: SettingsRepository? = null

        private fun sharedSettingsRepository(context: Context): SettingsRepository {
            return cachedSettingsRepo ?: synchronized(this) {
                cachedSettingsRepo ?: SettingsRepository(context.applicationContext).also {
                    cachedSettingsRepo = it
                }
            }
        }
    }
}

private enum class FakeDeleteBehavior {
    STANDARD_UNLINK_AND_DELETE_ROW,
    DROP_DB_ROW_KEEP_FILE_ON_DISK,
    OEM_MOVE_TO_TRASH_REQUIRE_WRITE_GRANT
}

private data class FakeMediaRow(
    val id: Long,
    val isVideo: Boolean,
    val displayName: String,
    var dataPath: String,
    val volumeName: String,
    val relativePath: String,
    var isTrashed: Boolean,
    var writeGrantedToCaller: Boolean = false
)

/**
 * Mirrors AOSP `MediaProvider` behaviors uncovered in our root-cause audit:
 * - Collection queries (`VIDEO_MEDIA` / `AUDIO_MEDIA`) exclude `IS_TRASHED = 1` by default.
 * - Single-ID queries (`VIDEO_MEDIA_ID` / `AUDIO_MEDIA_ID`) set `matchTrashed = MATCH_INCLUDE`!
 * - `checkAccess` enforces `resolveVolumeName(uri) == row.volumeName` when enabled.
 */
private class RealisticFakeMediaProvider : ContentProvider() {
    val rows = ConcurrentHashMap<Long, FakeMediaRow>()

    @Volatile
    var deleteBehavior: FakeDeleteBehavior = FakeDeleteBehavior.STANDARD_UNLINK_AND_DELETE_ROW

    @Volatile
    var enforceStrictVolumeCheck: Boolean = false

    @Volatile
    var recoverableConsentRequired: Boolean = false

    fun insertRow(row: FakeMediaRow) {
        rows[row.id] = row
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    @Suppress("DEPRECATION")
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        return queryInternal(uri, projection, includeTrashedFromExtras = null)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        cancellationSignal: android.os.CancellationSignal?
    ): Cursor {
        val matchTrashed = queryArgs?.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED, -1)
        val include = matchTrashed == MediaStore.MATCH_INCLUDE
        return queryInternal(uri, projection, includeTrashedFromExtras = if (matchTrashed == -1) null else include)
    }

    @Suppress("DEPRECATION")
    private fun queryInternal(
        uri: Uri,
        projection: Array<out String>?,
        includeTrashedFromExtras: Boolean?
    ): Cursor {
        val cols = projection ?: arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_TRASHED
        )
        val cursor = MatrixCursor(cols)
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull()?.takeIf { it >= 0L }

        if (id != null) {
            // AOSP MediaProvider.java:6994 & 7208 — single-ID URI defaults to MATCH_INCLUDE for trashed!
            val includeTrashed = includeTrashedFromExtras ?: true
            val row = rows[id]
            if (row != null && (includeTrashed || !row.isTrashed)) {
                cursor.addRow(buildCursorRow(cols, row))
            }
        } else {
            // Collection query defaults to MATCH_EXCLUDE for trashed!
            val kind = uri.pathSegments.getOrNull(1)?.lowercase(Locale.ROOT)
            val wantVideo = kind == "video"
            val includeTrashed = includeTrashedFromExtras ?: false
            for (row in rows.values) {
                if (row.isVideo == wantVideo && (includeTrashed || !row.isTrashed)) {
                    cursor.addRow(buildCursorRow(cols, row))
                }
            }
        }
        return cursor
    }

    @Suppress("DEPRECATION")
    private fun buildCursorRow(cols: Array<out String>, row: FakeMediaRow): Array<Any?> {
        return Array(cols.size) { idx ->
            when (cols[idx]) {
                MediaStore.MediaColumns._ID -> row.id
                MediaStore.MediaColumns.DATA -> row.dataPath
                MediaStore.MediaColumns.DISPLAY_NAME -> row.displayName
                MediaStore.MediaColumns.VOLUME_NAME -> row.volumeName
                MediaStore.MediaColumns.RELATIVE_PATH -> row.relativePath
                MediaStore.MediaColumns.IS_TRASHED -> if (row.isTrashed) 1 else 0
                MediaStore.MediaColumns.SIZE -> File(row.dataPath).takeIf { it.exists() }?.length() ?: 1024L
                MediaStore.MediaColumns.IS_PENDING -> 0
                MediaStore.MediaColumns.DURATION -> 60_000L
                MediaStore.MediaColumns.DATE_ADDED -> 1_700_000_000L
                MediaStore.MediaColumns.MIME_TYPE -> if (row.isVideo) "video/mp4" else "audio/mpeg"
                MediaStore.MediaColumns.BUCKET_ID -> "1"
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME -> row.relativePath.trim('/')
                MediaStore.MediaColumns.TITLE -> row.displayName
                else -> null
            }
        }
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        extras: Bundle?
    ): Int = update(uri, values, null, null)

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return 0
        val row = rows[id] ?: return 0
        if (!row.writeGrantedToCaller) {
            throw SecurityException("No write grant for $uri")
        }
        if (values?.containsKey(MediaStore.MediaColumns.IS_TRASHED) == true) {
            val trashed = values.getAsInteger(MediaStore.MediaColumns.IS_TRASHED) == 1
            row.isTrashed = trashed
        }
        return 1
    }

    override fun delete(uri: Uri, extras: Bundle?): Int = delete(uri, null, null)

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return 0
        val row = rows[id] ?: return 0
        if (!row.writeGrantedToCaller) {
            if (recoverableConsentRequired && Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                val pendingIntent = PendingIntent.getActivity(
                    context!!,
                    row.id.toInt(),
                    Intent(),
                    PendingIntent.FLAG_IMMUTABLE
                )
                throw RecoverableSecurityException(
                    null,
                    "User approval is required to delete this media item",
                    RecoverableSecurityException.UserAction("Allow deletion", pendingIntent)
                )
            }
            throw SecurityException("Caller lacks write permission for $uri")
        }
        checkVolumeIfRequired(uri, row)
        unlinkPrivileged(File(row.dataPath))
        rows.remove(id)
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull()
            ?: throw FileNotFoundException("Invalid id: $uri")
        val row = rows[id] ?: throw FileNotFoundException("Missing row: $uri")
        val file = File(row.dataPath)
        if (!file.exists()) throw FileNotFoundException("Missing backing file: ${row.dataPath}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    fun executeSystemDeleteConsent(uris: List<Uri>) {
        // Mirrors MediaProvider.createRequest: validate all URIs first!
        for (uri in uris) {
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull()
            if (id == null || !rows.containsKey(id)) {
                throw IllegalArgumentException("Invalid Uri: $uri")
            }
        }
        for (uri in uris) {
            val id = ContentUris.parseId(uri)
            val row = rows[id] ?: continue
            when (deleteBehavior) {
                FakeDeleteBehavior.STANDARD_UNLINK_AND_DELETE_ROW -> {
                    val unlinkAllowed = runCatching {
                        checkVolumeIfRequired(uri, row)
                        true
                    }.getOrDefault(false)
                    if (unlinkAllowed) {
                        unlinkPrivileged(File(row.dataPath))
                    }
                    // Mirrors MediaProvider.java:7750 — qb.delete runs even if checkAccess threw!
                    rows.remove(id)
                }

                FakeDeleteBehavior.DROP_DB_ROW_KEEP_FILE_ON_DISK -> {
                    rows.remove(id)
                }

                FakeDeleteBehavior.OEM_MOVE_TO_TRASH_REQUIRE_WRITE_GRANT -> {
                    val orig = File(row.dataPath)
                    val parent = orig.parentFile
                    if (parent != null && orig.exists()) {
                        parent.setWritable(true)
                        val trashed = File(parent, ".trashed-1799999999-${orig.name}")
                        orig.renameTo(trashed)
                        row.dataPath = trashed.absolutePath
                        parent.setWritable(false)
                    }
                    row.isTrashed = true
                }
            }
        }
    }

    fun executeSystemWriteGrant(uris: List<Uri>) {
        for (uri in uris) {
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: continue
            val row = rows[id] ?: continue
            row.writeGrantedToCaller = true
            // Simulate FUSE granting unlink access to the caller once WRITE_URI_PERMISSION is held.
            File(row.dataPath).parentFile?.setWritable(true)
        }
    }

    private fun checkVolumeIfRequired(uri: Uri, row: FakeMediaRow) {
        if (!enforceStrictVolumeCheck) return
        val rawVol = uri.pathSegments.firstOrNull()?.lowercase(Locale.ROOT) ?: "external"
        val resolvedUriVol = if (rawVol == "external") "external_primary" else rawVol
        if (resolvedUriVol != row.volumeName.lowercase(Locale.ROOT)) {
            throw IllegalArgumentException(
                "Volume $resolvedUriVol doesn't match ${row.volumeName} for ${row.dataPath}"
            )
        }
    }

    private fun unlinkPrivileged(file: File) {
        val parent = file.parentFile
        val wasWritable = parent?.canWrite() ?: true
        parent?.setWritable(true)
        file.delete()
        if (!wasWritable) {
            parent?.setWritable(false)
        }
    }
}

private class RealisticExternalDocumentsProvider : DocumentsProvider() {
    private val prefixToDir = ConcurrentHashMap<String, File>()

    fun registerVolumeRoot(volumeId: String, folderRel: String, backingDir: File) {
        val cleanRel = folderRel.trim('/')
        prefixToDir["${volumeId.uppercase(Locale.ROOT)}:$cleanRel"] = backingDir
        prefixToDir["${volumeId.lowercase(Locale.ROOT)}:$cleanRel"] = backingDir
    }

    override fun onCreate(): Boolean = true

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return MediaStoreDeletionSupport.isDocumentInsideTree(parentDocumentId, documentId)
    }

    override fun deleteDocument(documentId: String) {
        val matchingEntry = prefixToDir.entries.firstOrNull { (prefix, _) ->
            documentId.startsWith("$prefix/")
        } ?: throw FileNotFoundException("No SAF mapping for $documentId")
        val subPath = documentId.removePrefix("${matchingEntry.key}/")
        val target = File(matchingEntry.value, subPath)
        if (!target.exists()) throw FileNotFoundException("Missing SAF target $target")
        val parent = target.parentFile
        val wasWritable = parent?.canWrite() ?: true
        parent?.setWritable(true)
        val ok = target.delete()
        if (!wasWritable) parent?.setWritable(false)
        if (!ok) throw IllegalStateException("Failed to delete $target")
    }

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: emptyArray())
    override fun queryDocument(documentId: String?, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: emptyArray())
    override fun queryChildDocuments(
        parentDocumentId: String?,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor = MatrixCursor(projection ?: emptyArray())
    override fun openDocument(
        documentId: String?,
        mode: String?,
        signal: android.os.CancellationSignal?
    ): ParcelFileDescriptor = throw FileNotFoundException()
}

private class TestRequestHarness(
    private val context: Context,
    private val provider: RealisticFakeMediaProvider
) {
    private val seq = AtomicInteger(1)
    private val pendingActions = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<IntentSender, () -> Unit>()
    )
    val deleteRequestCalls = AtomicInteger(0)
    val writeRequestCalls = AtomicInteger(0)

    val requestFactory = object : SystemMediaRequestFactory {
        override fun createDeleteIntentSender(resolver: android.content.ContentResolver, uris: List<Uri>): IntentSender {
            // Mirrors MediaProvider.createRequest validation before returning PendingIntent!
            for (uri in uris) {
                val id = runCatching { ContentUris.parseId(uri) }.getOrNull()
                if (id == null || !provider.rows.containsKey(id)) {
                    throw IllegalArgumentException("Invalid Uri: $uri")
                }
            }
            deleteRequestCalls.incrementAndGet()
            val code = seq.getAndIncrement()
            val pi = PendingIntent.getActivity(
                context,
                code,
                Intent("com.malekplay.test.DELETE_$code"),
                PendingIntent.FLAG_IMMUTABLE
            )
            val sender = pi.intentSender
            pendingActions[sender] = { provider.executeSystemDeleteConsent(uris) }
            return sender
        }

        override fun createWriteIntentSender(resolver: android.content.ContentResolver, uris: List<Uri>): IntentSender {
            for (uri in uris) {
                val id = runCatching { ContentUris.parseId(uri) }.getOrNull()
                if (id == null || !provider.rows.containsKey(id)) {
                    throw IllegalArgumentException("Invalid Uri: $uri")
                }
            }
            writeRequestCalls.incrementAndGet()
            val code = seq.getAndIncrement()
            val pi = PendingIntent.getActivity(
                context,
                code,
                Intent("com.malekplay.test.WRITE_$code"),
                PendingIntent.FLAG_IMMUTABLE
            )
            val sender = pi.intentSender
            pendingActions[sender] = { provider.executeSystemWriteGrant(uris) }
            return sender
        }
    }

    fun approveIntentSender(intentSender: IntentSender) {
        pendingActions.remove(intentSender)?.invoke()
    }

    fun buildDialogBridge(
        approveIntentSenders: Boolean,
        safTreeToGrant: Uri?
    ): MediaDeletionDialogBridge = object : MediaDeletionDialogBridge {
        override suspend fun launchIntentSender(intentSender: IntentSender): Boolean {
            if (!approveIntentSenders) return false
            approveIntentSender(intentSender)
            return true
        }

        override suspend fun requestWriteStoragePermission(): Boolean = true

        override suspend fun requestSafDocumentTree(initialUri: Uri?): Uri? = safTreeToGrant

        override fun hasWriteStoragePermission(): Boolean = true

        override suspend fun notifySafFallbackPrompt() = Unit
    }
}
