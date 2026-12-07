package com.malekplay.data.deletion

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.ContextCompat
import com.malekplay.data.repository.MediaRepository
import com.malekplay.domain.model.MediaItem
import com.malekplay.player.ActivePlaybackDeletionBridge
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

data class MediaDeletionResult(
    val requestedCount: Int,
    val deletedItems: List<MediaItem>,
    val failedItems: List<MediaItem>,
    val cancelledByUser: Boolean,
    val userMessageAr: String?
) {
    val deletedCount: Int get() = deletedItems.size
    val failedCount: Int get() = failedItems.size
    val deletedUris: Set<Uri> get() = deletedItems.mapTo(LinkedHashSet()) { it.uri }
    val failedUris: Set<Uri> get() = failedItems.mapTo(LinkedHashSet()) { it.uri }
    val allDeleted: Boolean get() = requestedCount > 0 && deletedItems.size == requestedCount && failedItems.isEmpty()
}

interface MediaDeletionDialogBridge {
    suspend fun launchIntentSender(intentSender: IntentSender): Boolean
    suspend fun requestWriteStoragePermission(): Boolean
    suspend fun requestSafDocumentTree(initialUri: Uri?): Uri?
    fun hasWriteStoragePermission(): Boolean
    suspend fun notifySafFallbackPrompt()
}

interface SystemMediaRequestFactory {
    fun createDeleteIntentSender(resolver: ContentResolver, uris: List<Uri>): IntentSender
    fun createWriteIntentSender(resolver: ContentResolver, uris: List<Uri>): IntentSender
}

internal object AndroidSystemMediaRequestFactory : SystemMediaRequestFactory {
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    override fun createDeleteIntentSender(resolver: ContentResolver, uris: List<Uri>): IntentSender {
        return MediaStore.createDeleteRequest(resolver, uris).intentSender
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    override fun createWriteIntentSender(resolver: ContentResolver, uris: List<Uri>): IntentSender {
        return MediaStore.createWriteRequest(resolver, uris).intentSender
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MediaDeletionEntryPoint {
    fun mediaDeletionCoordinator(): MediaDeletionCoordinator
}

val LocalMediaDeletionCoordinator = staticCompositionLocalOf<MediaDeletionCoordinator?> { null }

fun resolveMediaDeletionCoordinator(context: Context): MediaDeletionCoordinator {
    return EntryPointAccessors.fromApplication(
        context.applicationContext,
        MediaDeletionEntryPoint::class.java
    ).mediaDeletionCoordinator()
}

/**
 * Application-scoped, ActivityResultRegistry-backed coordinator for both single-file
 * (`MediaDeleteButton`) and multi-file (`MediaBulkDeleteBar`) deletion across Android 6–16.
 *
 * Key guarantees:
 * 1. Survives Composable disposal, LazyList item recycling, AnimatedContent transitions,
 *    ContentObserver refreshes during `PermissionActivity`'s 300ms dismiss delay, and
 *    Activity rotation (`ActivityResultRegistry` fixed keys).
 * 2. Releases open ExoPlayer file descriptors before unlinking.
 * 3. Resolves volume-accurate MediaStore URIs (`external_primary` vs SD card UUID) so
 *    `MediaProvider.checkAccess` never aborts `deleteAndInvalidate` with a volume mismatch.
 * 4. Strictly verifies physical disk removal (`!File(dataPath).exists()` and no `.trashed-*`
 *    sibling) in addition to MediaStore removal (handling `IS_TRASHED = 1` on single-ID URIs).
 * 5. Upgrades stubborn OEM-trashed or SD-card files via `createWriteRequest` and SAF folder
 *    grants, and re-indexes any genuinely undeleted file immediately so MalekPlay never
 *    displays a fake deletion that reappears the next day.
 */
@Singleton
class MediaDeletionCoordinator internal constructor(
    private val appContext: Context,
    private val mediaRepository: MediaRepository,
    private val activePlaybackBridge: ActivePlaybackDeletionBridge,
    private val requestFactory: SystemMediaRequestFactory,
    private var dialogBridgeOverride: MediaDeletionDialogBridge? = null
) {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        mediaRepository: MediaRepository,
        activePlaybackBridge: ActivePlaybackDeletionBridge
    ) : this(
        appContext = appContext,
        mediaRepository = mediaRepository,
        activePlaybackBridge = activePlaybackBridge,
        requestFactory = AndroidSystemMediaRequestFactory,
        dialogBridgeOverride = null
    )

    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deletionMutex = Mutex()

    private val _isDeleting = MutableStateFlow(false)
    val isDeleting: StateFlow<Boolean> = _isDeleting.asStateFlow()

    @Volatile
    private var attachedActivityRef: WeakReference<ComponentActivity>? = null
    private var intentSenderLauncher: ActivityResultLauncher<IntentSenderRequest>? = null
    private var writePermissionLauncher: ActivityResultLauncher<String>? = null
    private var safTreeLauncher: ActivityResultLauncher<Uri?>? = null

    @Volatile
    private var pendingIntentSenderResult: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingWritePermissionResult: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingSafTreeResult: CompletableDeferred<Uri?>? = null

    private val activityDialogBridge = object : MediaDeletionDialogBridge {
        override suspend fun launchIntentSender(intentSender: IntentSender): Boolean =
            withContext(Dispatchers.Main.immediate) {
                val launcher = intentSenderLauncher ?: return@withContext false
                val deferred = CompletableDeferred<Boolean>()
                pendingIntentSenderResult = deferred
                try {
                    launcher.launch(IntentSenderRequest.Builder(intentSender).build())
                    deferred.await()
                } catch (_: Throwable) {
                    if (pendingIntentSenderResult === deferred) {
                        pendingIntentSenderResult = null
                    }
                    false
                }
            }

        override suspend fun requestWriteStoragePermission(): Boolean =
            withContext(Dispatchers.Main.immediate) {
                if (hasWriteStoragePermission()) return@withContext true
                val launcher = writePermissionLauncher ?: return@withContext false
                val deferred = CompletableDeferred<Boolean>()
                pendingWritePermissionResult = deferred
                try {
                    launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    deferred.await()
                } catch (_: Throwable) {
                    if (pendingWritePermissionResult === deferred) {
                        pendingWritePermissionResult = null
                    }
                    false
                }
            }

        override suspend fun requestSafDocumentTree(initialUri: Uri?): Uri? =
            withContext(Dispatchers.Main.immediate) {
                val launcher = safTreeLauncher ?: return@withContext null
                val deferred = CompletableDeferred<Uri?>()
                pendingSafTreeResult = deferred
                try {
                    launcher.launch(initialUri)
                    deferred.await()
                } catch (_: Throwable) {
                    if (pendingSafTreeResult === deferred) {
                        pendingSafTreeResult = null
                    }
                    null
                }
            }

        override fun hasWriteStoragePermission(): Boolean {
            return ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

        override suspend fun notifySafFallbackPrompt() {
            withContext(Dispatchers.Main.immediate) {
                Toast.makeText(
                    appContext,
                    "لحذف الملف نهائياً من بطاقة الذاكرة أو المجلد المحمي، اختر «استخدام هذا المجلد» لمرة واحدة.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun attachActivity(activity: ComponentActivity) {
        attachedActivityRef = WeakReference(activity)
        val registry = activity.activityResultRegistry

        intentSenderLauncher?.unregister()
        intentSenderLauncher = registry.register(
            KEY_INTENT_SENDER,
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            val deferred = pendingIntentSenderResult
            pendingIntentSenderResult = null
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(result.resultCode == Activity.RESULT_OK)
            }
        }

        writePermissionLauncher?.unregister()
        writePermissionLauncher = registry.register(
            KEY_WRITE_PERMISSION,
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            val deferred = pendingWritePermissionResult
            pendingWritePermissionResult = null
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(granted)
            }
        }

        safTreeLauncher?.unregister()
        safTreeLauncher = registry.register(
            KEY_SAF_DOCUMENT_TREE,
            InitialUriOpenDocumentTreeContract()
        ) { treeUri ->
            if (treeUri != null) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
            }
            val deferred = pendingSafTreeResult
            pendingSafTreeResult = null
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(treeUri)
            }
        }
    }

    fun detachActivity(activity: ComponentActivity) {
        if (attachedActivityRef?.get() === activity) {
            attachedActivityRef = null
            // If the Activity is finishing (not merely rotating), cancel any stranded awaiters.
            if (activity.isFinishing) {
                intentSenderLauncher?.unregister()
                writePermissionLauncher?.unregister()
                safTreeLauncher?.unregister()
                intentSenderLauncher = null
                writePermissionLauncher = null
                safTreeLauncher = null
                pendingIntentSenderResult?.takeIf { !it.isCompleted }?.complete(false)
                pendingIntentSenderResult = null
                pendingWritePermissionResult?.takeIf { !it.isCompleted }?.complete(false)
                pendingWritePermissionResult = null
                pendingSafTreeResult?.takeIf { !it.isCompleted }?.complete(null)
                pendingSafTreeResult = null
            }
        }
    }

    /**
     * Executes the deletion job on the coordinator's non-ephemeral [coordinatorScope]
     * so caller Composable disposal cannot cancel an in-flight system deletion flow.
     */
    suspend fun deleteMedia(items: List<MediaItem>): MediaDeletionResult {
        val uniqueItems = items.distinctBy { it.uri.toString() }
        if (uniqueItems.isEmpty()) {
            return MediaDeletionResult(
                requestedCount = 0,
                deletedItems = emptyList(),
                failedItems = emptyList(),
                cancelledByUser = false,
                userMessageAr = null
            )
        }
        return coordinatorScope.async {
            deletionMutex.withLock {
                _isDeleting.value = true
                try {
                    executeDeletionLocked(uniqueItems)
                } finally {
                    _isDeleting.value = false
                }
            }
        }.await()
    }

    /**
     * Launches deletion on the application-lived [coordinatorScope] so row removal,
     * LazyList recycling, or AnimatedContent exit never cancels the Toast or completion callback.
     */
    fun launchDeleteWithFeedback(
        items: List<MediaItem>,
        onCompleted: (MediaDeletionResult) -> Unit = {}
    ) {
        val snapshot = items.toList()
        coordinatorScope.launch {
            val result = deleteMedia(snapshot)
            withContext(Dispatchers.Main.immediate) {
                result.userMessageAr?.let { message ->
                    val duration = if (result.failedCount > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    Toast.makeText(appContext, message, duration).show()
                }
                onCompleted(result)
            }
        }
    }

    private suspend fun executeDeletionLocked(items: List<MediaItem>): MediaDeletionResult {
        val resolver = appContext.contentResolver
        val bridge = dialogBridgeOverride ?: activityDialogBridge

        // 1. Release any open ExoPlayer / MediaSession handles on target items first.
        activePlaybackBridge.releaseBeforeDelete(
            targetUris = items.mapTo(HashSet()) { it.uri },
            targetMediaIds = items.mapTo(HashSet()) { it.id }
        )

        // 2. Snapshot physical paths, real storage volumes, and initial MediaStore state on IO.
        val snapshots = withContext(Dispatchers.IO) {
            items.map { item -> MediaStoreDeletionSupport.inspectTarget(resolver, item) }
        }

        val confirmedDeleted = LinkedHashMap<String, MediaDeletionTarget>()
        var cancelledByUser = false

        fun isConfirmed(target: MediaDeletionTarget): Boolean =
            confirmedDeleted.containsKey(target.originalUri.toString())

        suspend fun refreshVerification(candidates: List<MediaDeletionTarget>) {
            if (candidates.isEmpty()) return
            withContext(Dispatchers.IO) {
                for (target in candidates) {
                    if (isConfirmed(target)) continue
                    val state = MediaStoreDeletionSupport.verifyTargetState(resolver, target)
                    if (state.isPermanentlyDeleted(target.dataPath)) {
                        // Evict any lingering stale MediaStore row if the physical file is already gone.
                        if (state.mediaStoreRowExists) {
                            runCatching {
                                MediaStoreDeletionSupport.deleteMediaStoreUriIncludeTrashed(
                                    resolver,
                                    target.actionUri
                                )
                            }
                        }
                        confirmedDeleted[target.originalUri.toString()] = target
                    }
                }
            }
        }

        // Pre-check: items already gone from both disk and MediaStore need no OS dialog.
        refreshVerification(snapshots)

        val remainingInitial = snapshots.filterNot(::isConfirmed)
        if (remainingInitial.isNotEmpty()) {
            when {
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P -> {
                    val hasPerm = bridge.hasWriteStoragePermission() ||
                        bridge.requestWriteStoragePermission()
                    if (!hasPerm) {
                        cancelledByUser = true
                    } else {
                        withContext(Dispatchers.IO) {
                            for (target in remainingInitial) {
                                MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                                if (!MediaStoreDeletionSupport.verifyTargetState(resolver, target)
                                        .isPermanentlyDeleted(target.dataPath)
                                ) {
                                    MediaStoreDeletionSupport.tryDeleteViaPersistedSafGrants(resolver, target)
                                }
                            }
                        }
                        refreshVerification(remainingInitial)
                    }
                }

                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                    cancelledByUser = executeApi29Deletion(
                        resolver = resolver,
                        bridge = bridge,
                        targets = remainingInitial,
                        refreshVerification = ::refreshVerification,
                        isConfirmed = ::isConfirmed
                    )
                }

                else -> {
                    cancelledByUser = executeApi30PlusDeletion(
                        resolver = resolver,
                        bridge = bridge,
                        targets = remainingInitial,
                        refreshVerification = ::refreshVerification,
                        isConfirmed = ::isConfirmed
                    )
                }
            }
        }

        // Final SAF fallback for any stubborn files still sitting on disk (e.g. SD card / OEM lock)
        // when the user did NOT cancel deletion.
        val stillOnDiskAfterPrimary = snapshots.filterNot(::isConfirmed)
        if (!cancelledByUser && stillOnDiskAfterPrimary.isNotEmpty()) {
            val safCandidates = withContext(Dispatchers.IO) {
                stillOnDiskAfterPrimary.filter { target ->
                    target.dataPath != null && File(target.dataPath).exists()
                }
            }
            if (safCandidates.isNotEmpty()) {
                // First try already-persisted SAF grants with zero prompt.
                withContext(Dispatchers.IO) {
                    for (target in safCandidates) {
                        if (MediaStoreDeletionSupport.tryDeleteViaPersistedSafGrants(resolver, target)) {
                            MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                        }
                    }
                }
                refreshVerification(safCandidates)

                val needingUserSafGrant = withContext(Dispatchers.IO) {
                    safCandidates.filter { target ->
                        !isConfirmed(target) && target.dataPath != null && File(target.dataPath).exists()
                    }
                }
                if (needingUserSafGrant.isNotEmpty()) {
                    cancelledByUser = promptSafFolderFallback(
                        resolver = resolver,
                        bridge = bridge,
                        targets = needingUserSafGrant,
                        refreshVerification = ::refreshVerification,
                        isConfirmed = ::isConfirmed
                    )
                }
            }
        }

        val deletedTargets = snapshots.filter(::isConfirmed)
        val failedTargets = snapshots.filterNot(::isConfirmed)

        // Synchronize MediaStore, MediaScanner, and Room truthfully!
        withContext(Dispatchers.IO) {
            if (deletedTargets.isNotEmpty()) {
                val deletedPaths = deletedTargets.mapNotNull { it.dataPath }
                MediaStoreDeletionSupport.scanPathsSync(appContext, deletedPaths)

                val purgeKeys = buildList {
                    deletedTargets.forEach { target ->
                        add(target.item.id)
                        add(target.originalUri.toString())
                        add(target.actionUri.toString())
                    }
                }
                mediaRepository.removeMediaUris(purgeKeys)
            }

            // CRITICAL ANTI-GHOST SAFEGUARD:
            // If MediaProvider deleted a SQLite row (`qb.delete`) while failing to delete the
            // physical file on disk (`File(dataPath).exists() == true`), immediately re-scan
            // that surviving path NOW so it stays honestly visible instead of vanishing today
            // and mysteriously reappearing tomorrow!
            val survivingDiskPaths = failedTargets
                .mapNotNull { it.dataPath }
                .filter { path -> File(path).exists() }
            if (survivingDiskPaths.isNotEmpty()) {
                MediaStoreDeletionSupport.scanPathsSync(appContext, survivingDiskPaths)
            }

            if (deletedTargets.isNotEmpty() || survivingDiskPaths.isNotEmpty()) {
                runCatching { mediaRepository.refresh() }
            }
        }

        val deletedItems = deletedTargets.map { it.item }
        val failedItems = failedTargets.map { it.item }
        return MediaDeletionResult(
            requestedCount = snapshots.size,
            deletedItems = deletedItems,
            failedItems = failedItems,
            cancelledByUser = cancelledByUser && deletedItems.isEmpty(),
            userMessageAr = buildArabicStatusMessage(
                requestedCount = snapshots.size,
                deletedCount = deletedItems.size,
                failedCount = failedItems.size,
                cancelledByUser = cancelledByUser
            )
        )
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun executeApi29Deletion(
        resolver: ContentResolver,
        bridge: MediaDeletionDialogBridge,
        targets: List<MediaDeletionTarget>,
        refreshVerification: suspend (List<MediaDeletionTarget>) -> Unit,
        isConfirmed: (MediaDeletionTarget) -> Boolean
    ): Boolean {
        var cancelled = false
        for (target in targets) {
            if (isConfirmed(target)) continue
            val recoverable = withContext(Dispatchers.IO) {
                try {
                    MediaStoreDeletionSupport.deleteDirectAndUnlink(
                        resolver = resolver,
                        target = target,
                        rethrowSecurityException = true
                    )
                    null
                } catch (se: SecurityException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        se is RecoverableSecurityException
                    ) {
                        se
                    } else {
                        null
                    }
                }
            }
            if (recoverable != null) {
                val approved = bridge.launchIntentSender(
                    recoverable.userAction.actionIntent.intentSender
                )
                if (!approved) {
                    cancelled = true
                    break
                }
                withContext(Dispatchers.IO) {
                    MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                }
            }
            refreshVerification(listOf(target))
        }
        return cancelled
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun executeApi30PlusDeletion(
        resolver: ContentResolver,
        bridge: MediaDeletionDialogBridge,
        targets: List<MediaDeletionTarget>,
        refreshVerification: suspend (List<MediaDeletionTarget>) -> Unit,
        isConfirmed: (MediaDeletionTarget) -> Boolean
    ): Boolean {
        // Stage A: Try direct deletion first (succeeds silently for files owned by MalekPlay,
        // direct file:// URIs, or folders with existing grants).
        withContext(Dispatchers.IO) {
            for (target in targets) {
                MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                if (!MediaStoreDeletionSupport.verifyTargetState(resolver, target)
                        .isPermanentlyDeleted(target.dataPath)
                ) {
                    MediaStoreDeletionSupport.tryDeleteViaPersistedSafGrants(resolver, target)
                }
            }
        }
        refreshVerification(targets)

        val needingConsent = targets.filter { !isConfirmed(it) && it.isMediaStoreUri }
        if (needingConsent.isEmpty()) return false

        // Stage B: Group by (volumeName, isVideo) and chunk <= 500 items so PermissionActivity
        // never receives mixed-volume or mixed audio+video generic batches, and stay well under
        // Android 16's 2,000-URI hard cap.
        val groupedBatches = needingConsent
            .groupBy { it.volumeName to it.isVideo }
            .values
            .flatMap { group -> group.chunked(MEDIA_DELETE_BATCH_LIMIT) }

        var userApprovedAtLeastOneBatch = false
        for (batch in groupedBatches) {
            val activeBatch = batch.filterNot(isConfirmed)
            if (activeBatch.isEmpty()) continue

            val intentSender = withContext(Dispatchers.IO) {
                buildResilientDeleteIntentSender(resolver, activeBatch)
            }
            if (intentSender == null) {
                // All URIs in this batch were already invalidated in MediaStore. Do not
                // unlink their filesystem paths without an explicit write/SAF grant:
                // a missing row does not prove that Android authorized physical deletion.
                refreshVerification(activeBatch)
                continue
            }

            val approved = bridge.launchIntentSender(intentSender)
            if (!approved) {
                // A declined batch is an explicit user cancellation even if earlier batches
                // were approved. Do not continue into write-grant or SAF fallback dialogs.
                return true
            }
            userApprovedAtLeastOneBatch = true

            // Adaptive settle loop: check immediately first (fast path when PermissionActivity
            // already deleted both the SQLite row and disk file), then retry direct purge/unlink
            // only for items still present or marked IS_TRASHED = 1.
            for (attempt in 0 until 5) {
                refreshVerification(activeBatch)
                if (activeBatch.all(isConfirmed)) break
                withContext(Dispatchers.IO) {
                    for (target in activeBatch) {
                        if (!isConfirmed(target)) {
                            MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                        }
                    }
                }
                refreshVerification(activeBatch)
                if (activeBatch.all(isConfirmed)) break
                if (attempt < 4) delay(120L)
            }
        }

        // Stage C: If the user approved deletion, yet an OEM ROM moved items to Recycle Bin
        // (`IS_TRASHED = 1`) or kept a MediaStore row alive while blocking unlink, escalate via
        // `MediaStore.createWriteRequest` so MalekPlay receives `FLAG_GRANT_WRITE_URI_PERMISSION`
        // directly and unlinks the file through FUSE (`deleteWithOtherUriGrants`).
        val survivingWithRow = withContext(Dispatchers.IO) {
            needingConsent.filter { target ->
                !isConfirmed(target) &&
                    MediaStoreDeletionSupport.verifyTargetState(resolver, target).mediaStoreRowExists
            }
        }
        if (userApprovedAtLeastOneBatch && survivingWithRow.isNotEmpty()) {
            val writeBatches = survivingWithRow
                .groupBy { it.volumeName }
                .values
                .flatMap { group -> group.chunked(MEDIA_DELETE_BATCH_LIMIT) }

            for (writeBatch in writeBatches) {
                val activeWriteBatch = writeBatch.filterNot(isConfirmed)
                if (activeWriteBatch.isEmpty()) continue
                val writeSender = withContext(Dispatchers.IO) {
                    buildResilientWriteIntentSender(resolver, activeWriteBatch)
                } ?: continue

                val writeApproved = bridge.launchIntentSender(writeSender)
                if (!writeApproved) return true

                withContext(Dispatchers.IO) {
                    for (target in activeWriteBatch) {
                        MediaStoreDeletionSupport.untrashAndDeleteWithWriteGrant(resolver, target)
                    }
                }
                refreshVerification(activeWriteBatch)
            }
        }

        return false
    }

    private suspend fun promptSafFolderFallback(
        resolver: ContentResolver,
        bridge: MediaDeletionDialogBridge,
        targets: List<MediaDeletionTarget>,
        refreshVerification: suspend (List<MediaDeletionTarget>) -> Unit,
        isConfirmed: (MediaDeletionTarget) -> Boolean
    ): Boolean {
        // Group by volume + parent folder so a batch of 20 files in the same SD-card folder
        // only asks for folder access ONCE!
        val byInitialUri = targets.groupBy { target ->
            MediaStoreDeletionSupport.buildInitialSafFolderUri(target)?.toString().orEmpty()
        }
        var notified = false
        for ((_, folderTargets) in byInitialUri) {
            val pendingInFolder = folderTargets.filterNot(isConfirmed)
            if (pendingInFolder.isEmpty()) continue

            // Re-check persisted grants first in case the previous iteration granted the volume root!
            withContext(Dispatchers.IO) {
                for (target in pendingInFolder) {
                    if (MediaStoreDeletionSupport.tryDeleteViaPersistedSafGrants(resolver, target)) {
                        MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                    }
                }
            }
            refreshVerification(pendingInFolder)
            val stillNeedingTree = pendingInFolder.filterNot(isConfirmed)
            if (stillNeedingTree.isEmpty()) continue

            if (!notified) {
                bridge.notifySafFallbackPrompt()
                notified = true
            }
            val initialUri = MediaStoreDeletionSupport.buildInitialSafFolderUri(stillNeedingTree.first())
            val grantedTree = bridge.requestSafDocumentTree(initialUri) ?: return true

            withContext(Dispatchers.IO) {
                // Apply the newly granted tree across ALL remaining targets (e.g. if user picked SD root).
                for (target in targets.filterNot(isConfirmed)) {
                    if (MediaStoreDeletionSupport.tryDeleteViaSafTree(resolver, grantedTree, target)) {
                        MediaStoreDeletionSupport.deleteDirectAndUnlink(resolver, target)
                    }
                }
            }
            refreshVerification(targets)
        }
        return false
    }

    private fun buildResilientDeleteIntentSender(
        resolver: ContentResolver,
        batch: List<MediaDeletionTarget>
    ): IntentSender? {
        val actionUris = batch.map { it.actionUri }.distinct()
        runCatching { return requestFactory.createDeleteIntentSender(resolver, actionUris) }
            .onFailure { error ->
                if (error !is IllegalArgumentException) return null
            }

        // Fallback 1: Filter to URIs that currently pass a live MediaStore row probe
        // (prevents 1 stale URI from crashing a 50-item bulk delete with IllegalArgumentException).
        val validActionUris = batch.mapNotNull { target ->
            val state = MediaStoreDeletionSupport.verifyTargetState(resolver, target)
            when {
                state.mediaStoreRowExists -> target.actionUri
                else -> null
            }
        }.distinct()
        if (validActionUris.isNotEmpty()) {
            runCatching { return requestFactory.createDeleteIntentSender(resolver, validActionUris) }
        }

        // Fallback 2: Try original `external` URIs for providers that only accept `external`.
        val validOriginalUris = batch.mapNotNull { target ->
            val state = MediaStoreDeletionSupport.verifyTargetState(resolver, target)
            if (state.mediaStoreRowExists) target.originalUri else null
        }.distinct()
        if (validOriginalUris.isNotEmpty()) {
            return runCatching {
                requestFactory.createDeleteIntentSender(resolver, validOriginalUris)
            }.getOrNull()
        }
        return null
    }

    private fun buildResilientWriteIntentSender(
        resolver: ContentResolver,
        batch: List<MediaDeletionTarget>
    ): IntentSender? {
        val validUris = batch.mapNotNull { target ->
            val state = MediaStoreDeletionSupport.verifyTargetState(resolver, target)
            if (state.mediaStoreRowExists) target.actionUri else null
        }.distinct()
        if (validUris.isEmpty()) return null
        return runCatching {
            requestFactory.createWriteIntentSender(resolver, validUris)
        }.recoverCatching {
            val originals = batch.map { it.originalUri }.distinct()
            requestFactory.createWriteIntentSender(resolver, originals)
        }.getOrNull()
    }

    private class InitialUriOpenDocumentTreeContract : ActivityResultContract<Uri?, Uri?>() {
        override fun createIntent(context: Context, input: Uri?): Intent {
            return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
                if (input != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
                }
            }
        }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
            return if (resultCode == Activity.RESULT_OK) intent?.data else null
        }
    }

    companion object {
        private const val KEY_INTENT_SENDER = "malekplay_media_delete_intent_sender"
        private const val KEY_WRITE_PERMISSION = "malekplay_media_delete_write_permission"
        private const val KEY_SAF_DOCUMENT_TREE = "malekplay_media_delete_saf_tree"

        internal fun buildArabicStatusMessage(
            requestedCount: Int,
            deletedCount: Int,
            failedCount: Int,
            cancelledByUser: Boolean
        ): String? {
            if (requestedCount <= 0) return null
            // A cancelled permission/SAF flow can still leave a real failed item on disk.
            // Keep silent only for a pure cancellation with no deletion attempt failure to report.
            if (deletedCount == 0 && cancelledByUser && failedCount == 0) return null

            if (requestedCount == 1) {
                return if (deletedCount == 1) {
                    "تم حذف الملف نهائياً من الجهاز"
                } else {
                    "تعذّر حذف الملف فعلياً من وحدة التخزين. بقي الملف ظاهراً لتجنب الحذف الوهمي."
                }
            }

            if (failedCount == 0 && deletedCount == requestedCount) {
                return when (deletedCount) {
                    2 -> "تم حذف ملفين نهائياً من الجهاز"
                    in 3..10 -> "تم حذف $deletedCount ملفات نهائياً من الجهاز"
                    else -> "تم حذف $deletedCount ملفاً نهائياً من الجهاز"
                }
            }

            if (deletedCount > 0 && failedCount > 0) {
                return "تم حذف $deletedCount وبقي $failedCount ملف دون حذف من وحدة التخزين (بقيت العناصر المتبقية محددة)."
            }

            return "تعذّر حذف الملفات المحددة من وحدة التخزين. تأكد من السماح بالحذف أو منح صلاحية المجلد."
        }
    }
}
