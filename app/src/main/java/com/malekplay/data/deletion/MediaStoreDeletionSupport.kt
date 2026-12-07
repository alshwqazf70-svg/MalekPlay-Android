package com.malekplay.data.deletion

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import com.malekplay.domain.model.MediaItem
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
internal const val MEDIA_DELETE_BATCH_LIMIT = 500
internal const val VOLUME_EXTERNAL_PRIMARY_NAME = "external_primary"
internal const val VOLUME_EXTERNAL_SYNTHETIC = "external"

internal data class MediaDeletionTarget(
    val item: MediaItem,
    val originalUri: Uri,
    val actionUri: Uri,
    val mediaStoreId: Long?,
    val volumeName: String,
    val isVideo: Boolean,
    val dataPath: String?,
    val relativePath: String?,
    val displayName: String,
    val existedInMediaStoreInitially: Boolean,
    val wasTrashedInitially: Boolean
) {
    val isDirectFileUri: Boolean
        get() = originalUri.scheme.equals("file", ignoreCase = true)

    val isMediaStoreUri: Boolean
        get() = originalUri.scheme.equals("content", ignoreCase = true) &&
            originalUri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true)
}

internal data class TargetVerificationState(
    val originalFileExistsOnDisk: Boolean,
    val currentMediaStoreFileExistsOnDisk: Boolean,
    val trashedSiblingExistsOnDisk: Boolean,
    val mediaStoreRowExists: Boolean,
    val isTrashedInMediaStore: Boolean,
    val currentMediaStoreDataPath: String?,
    val streamStillOpenable: Boolean,
    val mediaStoreQuerySucceeded: Boolean = true
) {
    val anyPhysicalFileExists: Boolean
        get() = originalFileExistsOnDisk || currentMediaStoreFileExistsOnDisk || trashedSiblingExistsOnDisk

    /**
     * Strict truth predicate:
     * 1. If ANY physical file (original path, renamed MediaStore path, or `.trashed-*` sibling)
     *    still exists on storage, deletion has NOT succeeded — even if MediaProvider already
     *    dropped the SQLite row (which would otherwise resurrect on the next MediaScanner pass).
     * 2. If `IS_TRASHED == 1` in MediaStore, the file was only moved to Recycle Bin, not deleted.
     * 3. When a physical path was known and is confirmed gone on disk (and not trashed/openable),
     *    the file is genuinely removed from storage.
     */
    fun isPermanentlyDeleted(knownDataPath: String?): Boolean {
        if (anyPhysicalFileExists) return false
        if (isTrashedInMediaStore) return false
        // A failed stream-open is NOT proof of deletion: it can also mean that scoped
        // storage or a provider denied read access while the MediaStore row still exists.
        // Require both the physical-path probes to be clear (above) AND the row/URI to be
        // gone. If a stale row remains after unlink, the coordinator must purge/resolve it
        // through the granted MediaStore request rather than reporting success prematurely.
        @Suppress("UNUSED_VARIABLE")
        val hasKnownPath = knownDataPath != null
        return mediaStoreQuerySucceeded && !mediaStoreRowExists && !streamStillOpenable
    }
}

internal object MediaStoreDeletionSupport {

    /**
     * Snapshots MediaStore columns (`DATA`, `VOLUME_NAME`, `IS_TRASHED`, `RELATIVE_PATH`)
     * BEFORE any deletion call, because once MediaProvider deletes a SQLite row without
     * unlinking the underlying file, `DATA` can no longer be queried from that URI.
     */
    @Suppress("DEPRECATION")
    fun inspectTarget(resolver: ContentResolver, item: MediaItem): MediaDeletionTarget {
        val uri = item.uri
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path?.takeIf { it.isNotBlank() }
            val file = path?.let(::File)
            return MediaDeletionTarget(
                item = item,
                originalUri = uri,
                actionUri = uri,
                mediaStoreId = null,
                volumeName = extractVolumeNameFromPath(path) ?: VOLUME_EXTERNAL_PRIMARY_NAME,
                isVideo = item.isVideo,
                dataPath = file?.absolutePath,
                relativePath = null,
                displayName = file?.name ?: item.displayTitle,
                existedInMediaStoreInitially = false,
                wasTrashedInitially = false
            )
        }

        val parsedId = parseMediaStoreId(uri)
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.MediaColumns.VOLUME_NAME)
                add(MediaStore.MediaColumns.RELATIVE_PATH)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.MediaColumns.IS_TRASHED)
            }
        }.toTypedArray()

        var rowFound = false
        var queriedId: Long? = null
        var rawDataPath: String? = null
        var rawVolumeName: String? = null
        var relativePath: String? = null
        var displayName: String? = null
        var isTrashed = false

        querySingleRowIncludeTrashed(resolver, uri, projection) { cursor ->
            rowFound = true
            queriedId = cursor.longOrNull(MediaStore.MediaColumns._ID)
            rawDataPath = cursor.stringOrNull(MediaStore.MediaColumns.DATA)
            displayName = cursor.stringOrNull(MediaStore.MediaColumns.DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                rawVolumeName = cursor.stringOrNull(MediaStore.MediaColumns.VOLUME_NAME)
                relativePath = cursor.stringOrNull(MediaStore.MediaColumns.RELATIVE_PATH)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                isTrashed = (cursor.intOrNull(MediaStore.MediaColumns.IS_TRASHED) ?: 0) == 1
            }
        }

        val resolvedPath = normalizeStoragePath(rawDataPath)
            ?: resolvePathViaFileDescriptor(resolver, uri)
        val effectiveId = queriedId ?: parsedId
        val resolvedVolume = resolveEffectiveVolumeName(
            queriedVolume = rawVolumeName,
            dataPath = resolvedPath,
            uri = uri
        )
        val actionUri = buildVolumeAwareMediaStoreUri(
            originalUri = uri,
            volumeName = resolvedVolume,
            mediaId = effectiveId,
            isVideo = item.isVideo
        )
        val effectiveDisplayName = displayName?.takeIf { it.isNotBlank() }
            ?: resolvedPath?.let { File(it).name }?.takeIf { it.isNotBlank() }
            ?: item.displayTitle

        return MediaDeletionTarget(
            item = item,
            originalUri = uri,
            actionUri = actionUri,
            mediaStoreId = effectiveId,
            volumeName = resolvedVolume,
            isVideo = item.isVideo,
            dataPath = resolvedPath,
            relativePath = relativePath?.trim()?.trim('/'),
            displayName = effectiveDisplayName,
            existedInMediaStoreInitially = rowFound,
            wasTrashedInitially = isTrashed
        )
    }

    /**
     * Verifies both physical storage and MediaStore state, including `IS_TRASHED = 1` rows
     * (which AOSP `MediaProvider` returns on single-ID URIs with `matchTrashed = MATCH_INCLUDE`).
     */
    @Suppress("DEPRECATION")
    fun verifyTargetState(
        resolver: ContentResolver,
        target: MediaDeletionTarget
    ): TargetVerificationState {
        if (target.isDirectFileUri) {
            val exists = target.dataPath?.let { File(it).exists() } == true
            return TargetVerificationState(
                originalFileExistsOnDisk = exists,
                currentMediaStoreFileExistsOnDisk = false,
                trashedSiblingExistsOnDisk = false,
                mediaStoreRowExists = false,
                isTrashedInMediaStore = false,
                currentMediaStoreDataPath = null,
                streamStillOpenable = exists
            )
        }

        val originalExists = target.dataPath?.let { File(it).exists() } == true
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.MediaColumns.IS_TRASHED)
            }
        }.toTypedArray()

        var rowExists = false
        var isTrashed = false
        var currentDataPath: String? = null
        var allQueriesSucceeded = true

        val candidateUris = if (target.actionUri != target.originalUri) {
            listOf(target.actionUri, target.originalUri)
        } else {
            listOf(target.actionUri)
        }

        for (candidate in candidateUris) {
            val querySucceeded = querySingleRowIncludeTrashed(resolver, candidate, projection) { cursor ->
                rowExists = true
                currentDataPath = normalizeStoragePath(
                    cursor.stringOrNull(MediaStore.MediaColumns.DATA)
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    isTrashed = (cursor.intOrNull(MediaStore.MediaColumns.IS_TRASHED) ?: 0) == 1
                }
            }
            if (!querySucceeded) allQueriesSucceeded = false
            if (rowExists) break
        }

        val currentFileExists = currentDataPath
            ?.takeIf { it != target.dataPath }
            ?.let { File(it).exists() } == true
        val trashedSiblings = findTrashedSiblingFiles(target.dataPath, target.displayName)
        val streamOpenable = if (target.dataPath == null && currentDataPath == null) {
            candidateUris.any { uri -> canOpenStream(resolver, uri) }
        } else {
            originalExists || currentFileExists || (rowExists && canOpenStream(resolver, target.actionUri))
        }

        return TargetVerificationState(
            originalFileExistsOnDisk = originalExists,
            currentMediaStoreFileExistsOnDisk = currentFileExists,
            trashedSiblingExistsOnDisk = trashedSiblings.isNotEmpty(),
            mediaStoreRowExists = rowExists,
            isTrashedInMediaStore = isTrashed,
            currentMediaStoreDataPath = currentDataPath,
            streamStillOpenable = streamOpenable,
            mediaStoreQuerySucceeded = allQueriesSucceeded
        )
    }

    /**
     * Attempts direct deletion in MediaStore (including trashed items on API 30+)
     * and direct filesystem unlink via FUSE.
     *
     * Rethrows [SecurityException] ONLY when called in `rethrowSecurityException = true` mode
     * (used on Android 10 API 29 to capture [android.app.RecoverableSecurityException]).
     */
    fun deleteDirectAndUnlink(
        resolver: ContentResolver,
        target: MediaDeletionTarget,
        rethrowSecurityException: Boolean = false
    ) {
        if (target.isDirectFileUri) {
            target.dataPath?.let { runCatching { File(it).delete() } }
            return
        }

        val uris = if (target.actionUri != target.originalUri) {
            listOf(target.actionUri, target.originalUri)
        } else {
            listOf(target.actionUri)
        }

        var capturedSecurity: SecurityException? = null
        for (uri in uris) {
            try {
                deleteMediaStoreUriIncludeTrashed(resolver, uri)
            } catch (se: SecurityException) {
                if (capturedSecurity == null) capturedSecurity = se
            } catch (_: Throwable) {
                // Ignore provider quirks and verify disk/db state afterward.
            }
        }

        // Do not unlink a MediaStore-backed filesystem path here. A successful
        // resolver.delete() may remove the database row even when MediaProvider/FUSE
        // failed to unlink the actual file. Direct File.delete() at this point can bypass
        // Android's scoped-storage authorization boundary and can also hide a surviving
        // file from verification. Physical unlink is allowed only for file:// targets,
        // an explicit createWriteRequest grant (untrashAndDeleteWithWriteGrant), or SAF.
        // The coordinator verifies disk state and escalates to SAF when the file survives.

        if (rethrowSecurityException && capturedSecurity != null) {
            val postState = verifyTargetState(resolver, target)
            if (!postState.isPermanentlyDeleted(target.dataPath)) {
                throw capturedSecurity
            }
        }
    }

    /**
     * Executed after `MediaStore.createWriteRequest` grants `FLAG_GRANT_WRITE_URI_PERMISSION`
     * to our app for stubborn OEM-trashed or FUSE-protected URIs:
     * 1. Reads any updated `.trashed-*` path from MediaStore.
     * 2. Clears `IS_TRASHED` if set so FUSE write/unlink checks treat it as an active owned grant.
     * 3. Unlinks the physical file(s) via FUSE (`deleteWithOtherUriGrants` in MediaProvider).
     * 4. Deletes the MediaStore row with `MATCH_TRASHED = MATCH_INCLUDE`.
     */
    fun untrashAndDeleteWithWriteGrant(
        resolver: ContentResolver,
        target: MediaDeletionTarget
    ) {
        val preState = verifyTargetState(resolver, target)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && preState.isTrashedInMediaStore) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_TRASHED, 0)
                }
                val extras = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                    putBoolean("android:query-arg-allow-movement", true)
                }
                resolver.update(target.actionUri, values, extras)
            }
        }
        val postUntrashState = verifyTargetState(resolver, target)
        unlinkTargetPaths(target, extraPath = postUntrashState.currentMediaStoreDataPath ?: preState.currentMediaStoreDataPath)
        runCatching { deleteMediaStoreUriIncludeTrashed(resolver, target.actionUri) }
        if (target.actionUri != target.originalUri) {
            runCatching { deleteMediaStoreUriIncludeTrashed(resolver, target.originalUri) }
        }
        unlinkTargetPaths(target, extraPath = postUntrashState.currentMediaStoreDataPath ?: preState.currentMediaStoreDataPath)
    }

    fun deleteMediaStoreUriIncludeTrashed(resolver: ContentResolver, uri: Uri): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val extras = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            try {
                return resolver.delete(uri, extras)
            } catch (_: UnsupportedOperationException) {
                // Fall back to legacy overload for custom/test ContentProviders.
            } catch (_: IllegalArgumentException) {
                return 0
            }
        }
        return try {
            resolver.delete(uri, null, null)
        } catch (_: IllegalArgumentException) {
            0
        }
    }

    fun unlinkTargetPaths(target: MediaDeletionTarget, extraPath: String?) {
        target.dataPath?.let { path ->
            runCatching { File(path).delete() }
        }
        extraPath?.takeIf { it.isNotBlank() && it != target.dataPath }?.let { path ->
            runCatching { File(path).delete() }
        }
        findTrashedSiblingFiles(target.dataPath, target.displayName).forEach { sibling ->
            runCatching { sibling.delete() }
        }
    }

    /**
     * Checks whether the user has ALREADY granted a persistable SAF `DocumentTree` covering
     * `target.dataPath` (for example on a removable SD card or OEM-restricted folder), and if so,
     * permanently deletes the document via `DocumentsContract.deleteDocument`.
     */
    fun tryDeleteViaPersistedSafGrants(
        resolver: ContentResolver,
        target: MediaDeletionTarget
    ): Boolean {
        val docIds = candidateExternalStorageDocumentIds(target)
        if (docIds.isEmpty()) return false
        val persistedTrees = runCatching { resolver.persistedUriPermissions }
            .getOrDefault(emptyList())
            .filter { it.isWritePermission && it.uri.authority == EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY }
            .map { it.uri }
        if (persistedTrees.isEmpty()) return false

        for (treeUri in persistedTrees) {
            if (tryDeleteViaSafTree(resolver, treeUri, docIds)) {
                return true
            }
        }
        return false
    }

    fun tryDeleteViaSafTree(
        resolver: ContentResolver,
        treeUri: Uri,
        target: MediaDeletionTarget
    ): Boolean {
        val docIds = candidateExternalStorageDocumentIds(target)
        if (docIds.isEmpty()) return false
        return tryDeleteViaSafTree(resolver, treeUri, docIds)
    }

    private fun tryDeleteViaSafTree(
        resolver: ContentResolver,
        treeUri: Uri,
        candidateDocIds: List<String>
    ): Boolean {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return false
        for (docId in candidateDocIds) {
            if (!isDocumentInsideTree(treeDocId, docId)) continue
            val docUri = runCatching {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            }.getOrNull() ?: continue
            val deleted = runCatching {
                DocumentsContract.deleteDocument(resolver, docUri)
            }.getOrDefault(false)
            if (deleted) return true
        }
        return false
    }

    /**
     * Builds an `EXTRA_INITIAL_URI` pointing Android's SAF folder picker directly at the parent
     * directory (or volume root) of a stubborn file on SD card / OEM-restricted storage.
     */
    fun buildInitialSafFolderUri(target: MediaDeletionTarget): Uri? {
        val docId = candidateExternalStorageDocumentIds(target).firstOrNull() ?: return null
        val colonIndex = docId.indexOf(':')
        if (colonIndex <= 0) return null
        val volumePrefix = docId.substring(0, colonIndex)
        val relFile = docId.substring(colonIndex + 1)
        val parentRel = relFile.substringBeforeLast('/', missingDelimiterValue = "")
        val folderDocId = if (parentRel.isNotEmpty()) "$volumePrefix:$parentRel" else "$volumePrefix:"
        return runCatching {
            DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY, folderDocId)
        }.getOrNull()
    }

    internal fun candidateExternalStorageDocumentIds(target: MediaDeletionTarget): List<String> {
        val results = LinkedHashSet<String>()
        target.dataPath?.let { results.addAll(candidateExternalStorageDocumentIds(it)) }
        val fileName = target.dataPath?.let { File(it).name }?.takeIf { it.isNotBlank() }
            ?: target.displayName.takeIf { it.isNotBlank() }
        if (fileName != null) {
            val relDir = target.relativePath?.trim('/')?.takeIf { it.isNotBlank() }
            val relFile = if (relDir != null) "$relDir/$fileName" else fileName
            val vol = target.volumeName.trim()
            if (vol.equals(VOLUME_EXTERNAL_PRIMARY_NAME, ignoreCase = true) ||
                vol.equals(VOLUME_EXTERNAL_SYNTHETIC, ignoreCase = true) ||
                vol.isEmpty()
            ) {
                if (relDir != null) results.add("primary:$relFile")
            } else {
                results.add("${vol.uppercase(Locale.ROOT)}:$relFile")
                results.add("${vol.lowercase(Locale.ROOT)}:$relFile")
            }
        }
        return results.toList()
    }

    internal fun isDocumentInsideTree(treeDocId: String, targetDocId: String): Boolean {
        val treeColon = treeDocId.indexOf(':')
        val targetColon = targetDocId.indexOf(':')
        if (treeColon <= 0 || targetColon <= 0) return false
        val treeVol = treeDocId.substring(0, treeColon)
        val targetVol = targetDocId.substring(0, targetColon)
        if (!treeVol.equals(targetVol, ignoreCase = true)) return false
        val treeRel = treeDocId.substring(treeColon + 1).trim('/')
        val targetRel = targetDocId.substring(targetColon + 1).trim('/')
        if (targetRel.isEmpty()) return false
        if (treeRel.isEmpty()) return true
        return targetRel == treeRel || targetRel.startsWith("$treeRel/")
    }

    /**
     * Maps `/storage/emulated/0/Movies/a.mp4` -> `["primary:Movies/a.mp4"]`
     * and `/storage/34A1-9B02/Music/b.mp3` -> `["34A1-9B02:Music/b.mp3", "34a1-9b02:Music/b.mp3"]`.
     */
    internal fun candidateExternalStorageDocumentIds(rawPath: String): List<String> {
        val path = normalizeStoragePath(rawPath) ?: return emptyList()
        val emulatedMatch = EMULATED_STORAGE_REGEX.find(path)
        if (emulatedMatch != null) {
            val rel = emulatedMatch.groupValues[2].trimStart('/')
            return if (rel.isNotEmpty()) listOf("primary:$rel") else emptyList()
        }
        if (path.startsWith("/sdcard/")) {
            val rel = path.removePrefix("/sdcard/").trimStart('/')
            return if (rel.isNotEmpty()) listOf("primary:$rel") else emptyList()
        }
        if (path.startsWith("/storage/self/primary/")) {
            val rel = path.removePrefix("/storage/self/primary/").trimStart('/')
            return if (rel.isNotEmpty()) listOf("primary:$rel") else emptyList()
        }
        val secondaryMatch = SECONDARY_STORAGE_REGEX.find(path)
        if (secondaryMatch != null) {
            val rawVol = secondaryMatch.groupValues[1]
            val rel = secondaryMatch.groupValues[2].trimStart('/')
            if (rawVol.isNotEmpty() && rel.isNotEmpty() &&
                !rawVol.equals("emulated", ignoreCase = true) &&
                !rawVol.equals("self", ignoreCase = true)
            ) {
                return listOf(
                    "$rawVol:$rel",
                    "${rawVol.uppercase(Locale.ROOT)}:$rel",
                    "${rawVol.lowercase(Locale.ROOT)}:$rel"
                ).distinct()
            }
        }
        return emptyList()
    }

    /**
     * Triggers Android's `MediaScannerConnection.scanFile` so:
     * - Deleted paths are immediately evicted from system MediaStore / MTP / File Manager views.
     * - Surviving paths whose SQLite row was prematurely removed by `MediaProvider` are
     *   immediately re-indexed now rather than silently reappearing the next day.
     */
    fun scanPathsSync(context: Context, paths: Collection<String>, timeoutMs: Long = 1_500L) {
        val distinct = paths.mapNotNull { normalizeStoragePath(it) }.distinct()
        if (distinct.isEmpty()) return
        val appContext = context.applicationContext
        val isRobolectric = Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        if (isRobolectric) {
            runCatching {
                MediaScannerConnection.scanFile(appContext, distinct.toTypedArray(), null, null)
            }
            return
        }
        val latch = CountDownLatch(distinct.size)
        runCatching {
            MediaScannerConnection.scanFile(
                appContext,
                distinct.toTypedArray(),
                null
            ) { _, _ ->
                latch.countDown()
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    internal fun buildVolumeAwareMediaStoreUri(
        originalUri: Uri,
        volumeName: String,
        mediaId: Long?,
        isVideo: Boolean
    ): Uri {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return originalUri
        if (!originalUri.scheme.equals("content", ignoreCase = true)) return originalUri
        if (!originalUri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true)) return originalUri
        val id = mediaId ?: return originalUri
        val safeVolume = volumeName.trim().lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() && it != VOLUME_EXTERNAL_SYNTHETIC }
            ?: VOLUME_EXTERNAL_PRIMARY_NAME
        val segments = originalUri.pathSegments
        val kind = segments.getOrNull(1)?.lowercase(Locale.ROOT)
        return runCatching {
            val base = when (kind) {
                "video" -> MediaStore.Video.Media.getContentUri(safeVolume)
                "audio" -> MediaStore.Audio.Media.getContentUri(safeVolume)
                "images" -> MediaStore.Images.Media.getContentUri(safeVolume)
                "file" -> MediaStore.Files.getContentUri(safeVolume)
                else -> if (isVideo) {
                    MediaStore.Video.Media.getContentUri(safeVolume)
                } else {
                    MediaStore.Audio.Media.getContentUri(safeVolume)
                }
            }
            ContentUris.withAppendedId(base, id)
        }.getOrDefault(originalUri)
    }

    internal fun resolveEffectiveVolumeName(
        queriedVolume: String?,
        dataPath: String?,
        uri: Uri
    ): String {
        val fromPath = extractVolumeNameFromPath(dataPath)
        val fromQuery = queriedVolume?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it != VOLUME_EXTERNAL_SYNTHETIC }
        // Path volume wins when MediaStore reported generic "external" or mismatched synthetic view.
        if (fromPath != null) return fromPath
        if (fromQuery != null) return fromQuery
        val fromUri = uri.pathSegments.firstOrNull()?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it != VOLUME_EXTERNAL_SYNTHETIC }
        return fromUri ?: VOLUME_EXTERNAL_PRIMARY_NAME
    }

    /**
     * Mirrors AOSP `FileUtils.extractVolumeName`:
     * - `/storage/emulated/0/...` -> `"external_primary"`
     * - `/storage/34A1-9B02/...`  -> `"34a1-9b02"`
     */
    internal fun extractVolumeNameFromPath(rawPath: String?): String? {
        val path = normalizeStoragePath(rawPath) ?: return null
        if (EMULATED_STORAGE_REGEX.containsMatchIn(path) ||
            path.startsWith("/sdcard/") ||
            path.startsWith("/storage/self/primary/")
        ) {
            return VOLUME_EXTERNAL_PRIMARY_NAME
        }
        val secondary = SECONDARY_STORAGE_REGEX.find(path)?.groupValues?.getOrNull(1)
        if (!secondary.isNullOrBlank() &&
            !secondary.equals("emulated", ignoreCase = true) &&
            !secondary.equals("self", ignoreCase = true)
        ) {
            return secondary.lowercase(Locale.ROOT)
        }
        return null
    }

    /**
     * Normalizes kernel FUSE passthrough paths back to canonical `/storage/...` paths:
     * - `/mnt/pass_through/0/emulated/0/Movies/x.mp4` -> `/storage/emulated/0/Movies/x.mp4`
     * - `/mnt/user/0/emulated/0/Movies/x.mp4` -> `/storage/emulated/0/Movies/x.mp4`
     * - `/mnt/media_rw/34A1-9B02/Music/y.mp3` -> `/storage/34A1-9B02/Music/y.mp3`
     */
    internal fun normalizeStoragePath(rawPath: String?): String? {
        val trimmed = rawPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        PASS_THROUGH_EMULATED_REGEX.find(trimmed)?.let { match ->
            val userId = match.groupValues[1]
            val rest = match.groupValues[2]
            return "/storage/emulated/$userId/$rest"
        }
        PASS_THROUGH_SECONDARY_REGEX.find(trimmed)?.let { match ->
            val vol = match.groupValues[1]
            val rest = match.groupValues[2]
            return "/storage/$vol/$rest"
        }
        MNT_MEDIA_RW_REGEX.find(trimmed)?.let { match ->
            val vol = match.groupValues[1]
            val rest = match.groupValues[2]
            return "/storage/$vol/$rest"
        }
        return trimmed
    }

    internal fun findTrashedSiblingFiles(dataPath: String?, displayName: String): List<File> {
        val path = dataPath?.takeIf { it.isNotBlank() } ?: return emptyList()
        val original = File(path)
        val parent = original.parentFile ?: return emptyList()
        val candidates = setOfNotNull(
            original.name.takeIf { it.isNotBlank() },
            displayName.takeIf { it.isNotBlank() }
        )
        if (candidates.isEmpty()) return emptyList()
        val files = runCatching { parent.listFiles() }.getOrNull() ?: return emptyList()
        return files.filter { file ->
            val name = file.name
            if (!name.startsWith(".trashed-")) return@filter false
            // AOSP MediaProvider pattern: `.trashed-<expirationEpochSec>-<originalDisplayName>`
            val afterPrefix = name.removePrefix(".trashed-")
            val dashIdx = afterPrefix.indexOf('-')
            if (dashIdx <= 0) return@filter false
            val tsPart = afterPrefix.substring(0, dashIdx)
            val originalPart = afterPrefix.substring(dashIdx + 1)
            tsPart.all(Char::isDigit) && candidates.any { it.equals(originalPart, ignoreCase = true) }
        }
    }

    internal fun parseMediaStoreId(uri: Uri): Long? {
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        if (!uri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true)) return null
        return runCatching { ContentUris.parseId(uri) }.getOrNull()?.takeIf { it >= 0L }
    }

    private fun resolvePathViaFileDescriptor(resolver: ContentResolver, uri: Uri): String? {
        return runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val link = Os.readlink("/proc/self/fd/${pfd.fd}")
                if (link.isNullOrBlank() || link.endsWith(" (deleted)")) null
                else normalizeStoragePath(link)
            }
        }.getOrNull()
    }

    private fun canOpenStream(resolver: ContentResolver, uri: Uri): Boolean = try {
        resolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (_: FileNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        // When an item still exists in MediaStore without read access, treat conservatively;
        // callers pair this with rowExists and physical file checks.
        false
    } catch (_: Throwable) {
        false
    }

    private inline fun querySingleRowIncludeTrashed(
        resolver: ContentResolver,
        uri: Uri,
        projection: Array<String>,
        block: (Cursor) -> Unit
    ): Boolean {
        val cursor = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val args = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                try {
                    resolver.query(uri, projection, args, null)
                } catch (_: UnsupportedOperationException) {
                    resolver.query(uri, projection, null, null, null)
                }
            } else {
                resolver.query(uri, projection, null, null, null)
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        } ?: return false

        cursor.use { c ->
            if (c.moveToFirst()) {
                block(c)
            }
        }
        return true
    }

    private fun Cursor.stringOrNull(column: String): String? {
        val idx = getColumnIndex(column)
        if (idx < 0 || isNull(idx)) return null
        return getString(idx)?.takeIf { it.isNotBlank() }
    }

    private fun Cursor.longOrNull(column: String): Long? {
        val idx = getColumnIndex(column)
        if (idx < 0 || isNull(idx)) return null
        return runCatching { getLong(idx) }.getOrNull()
    }

    private fun Cursor.intOrNull(column: String): Int? {
        val idx = getColumnIndex(column)
        if (idx < 0 || isNull(idx)) return null
        return runCatching { getInt(idx) }.getOrNull()
    }

    private val EMULATED_STORAGE_REGEX = Regex("""^/storage/emulated/(\d+)/(.*)$""")
    private val SECONDARY_STORAGE_REGEX = Regex("""^/storage/([^/]+)/(.*)$""")
    private val PASS_THROUGH_EMULATED_REGEX =
        Regex("""^/mnt/(?:pass_through|user)/\d+/emulated/(\d+)/(.*)$""")
    private val PASS_THROUGH_SECONDARY_REGEX =
        Regex("""^/mnt/(?:pass_through|user)/\d+/([^/]+)/(.*)$""")
    private val MNT_MEDIA_RW_REGEX = Regex("""^/mnt/media_rw/([^/]+)/(.*)$""")
}
