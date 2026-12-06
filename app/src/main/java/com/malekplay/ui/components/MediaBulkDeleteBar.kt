package com.malekplay.ui.components

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import android.annotation.SuppressLint
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.malekplay.domain.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class DeleteAttempt {
    DELETED,
    FAILED,
    APPROVAL_DENIED
}

internal fun distinctMediaStoreDeleteUriStrings(values: Iterable<String>): List<String> =
    values.toCollection(LinkedHashSet()).toList()

internal fun isMediaStoreDeleteUriString(value: String): Boolean {
    val parsed = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    return parsed.scheme.equals("content", ignoreCase = true) &&
        parsed.rawAuthority == "media" &&
        parsed.path?.startsWith("/") == true
}

private suspend fun mediaStoreItemExists(
    resolver: ContentResolver,
    uri: Uri
): Boolean = withContext(Dispatchers.IO) {
    // A null cursor is treated as an unverifiable result, never as proof of deletion.
    resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
        ?.use { it.moveToFirst() } ?: true
}

@SuppressLint("NewApi")
private suspend fun deleteMediaStoreItemBeforeAndroid11(
    resolver: ContentResolver,
    uri: Uri,
    requestApproval: suspend (IntentSender) -> Boolean
): DeleteAttempt {
    try {
        withContext(Dispatchers.IO) {
            resolver.delete(uri, null, null)
        }
        // A positive row count is not sufficient on OEM MediaStore providers:
        // verify that the item is no longer addressable before reporting success.
        return if (mediaStoreItemExists(resolver, uri)) {
            DeleteAttempt.FAILED
        } else {
            DeleteAttempt.DELETED
        }
    } catch (security: SecurityException) {
        val recoverable = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            security as? RecoverableSecurityException
        } else {
            null
        } ?: return DeleteAttempt.FAILED

        if (!requestApproval(recoverable.userAction.actionIntent.intentSender)) {
            return DeleteAttempt.APPROVAL_DENIED
        }

        withContext(Dispatchers.IO) {
            resolver.delete(uri, null, null)
        }
        // Re-query after the user's recoverable approval; RESULT_OK alone
        // does not prove that the provider actually removed the media row.
        return if (mediaStoreItemExists(resolver, uri)) {
            DeleteAttempt.FAILED
        } else {
            DeleteAttempt.DELETED
        }
    }
}

/**
 * Shared bulk-delete action for every library surface.
 *
 * Android 11+ receives one platform batch-delete request. Android 10 does not
 * expose a batch-consent API for MediaStore: protected items require their own
 * RecoverableSecurityException approval. If the user declines, the remaining
 * batch is left untouched instead of showing a chain of further dialogs.
 */
@Composable
fun MediaBulkDeleteBar(
    mediaItems: List<MediaItem>,
    onDeleted: () -> Unit,
    onClearSelection: () -> Unit,
    modifier: Modifier = Modifier,
    onRemoveDeleted: (Set<Uri>) -> Unit = {}
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var showConfirmation by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    var pendingApproval by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var pendingPermission by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var pendingSafTargets by remember { mutableStateOf<List<Pair<Uri, SafMediaDeleteTarget>>>(emptyList()) }

    val safTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        val targets = pendingSafTargets
        pendingSafTargets = emptyList()
        if (tree != null && targets.isNotEmpty()) {
            scope.launch {
                val deleted = LinkedHashSet<Uri>()
                for ((uri, target) in targets) {
                    if (deleteExactSafMediaTarget(resolver, tree, target) &&
                        !safTargetStillExists(target)
                    ) deleted.add(uri)
                }
                if (deleted.isNotEmpty()) {
                    onRemoveDeleted(deleted)
                    onDeleted()
                    Toast.makeText(
                        context,
                        "تم حذف ${deleted.size} ملف فعليًا من المجلد المحدد",
                        Toast.LENGTH_LONG
                    ).show()
                    if (deleted.size == targets.size) onClearSelection()
                } else {
                    Toast.makeText(
                        context,
                        "لم يؤكد مدير الملفات حذف أي ملف؛ بقيت العناصر دون اعتبارها محذوفة",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } else if (targets.isNotEmpty()) {
            Toast.makeText(context, "لم يتم اختيار مجلد؛ بقيت الملفات المحددة", Toast.LENGTH_LONG).show()
        }
    }

    val approvalLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        pendingApproval?.let { deferred ->
            if (!deferred.isCompleted) {
                deferred.complete(result.resultCode == Activity.RESULT_OK)
            }
        }
        pendingApproval = null
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingPermission?.let { deferred ->
            if (!deferred.isCompleted) deferred.complete(granted)
        }
        pendingPermission = null
    }

    if (mediaItems.isEmpty()) return

    val uniqueUriStrings = remember(mediaItems) {
        distinctMediaStoreDeleteUriStrings(mediaItems.map { it.uri.toString() })
    }
    val selectedCount = uniqueUriStrings.size

    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = MaterialTheme.shapes.large
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "$selectedCount ملف محدد",
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleSmall
            )
            TextButton(
                enabled = !isDeleting,
                onClick = onClearSelection
            ) { Text("إلغاء") }
            TextButton(
                enabled = !isDeleting,
                onClick = { showConfirmation = true }
            ) {
                Text(
                    if (isDeleting) "جارٍ الحذف..." else "حذف المحدد",
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }

    if (showConfirmation) {
        AlertDialog(
            onDismissRequest = { if (!isDeleting) showConfirmation = false },
            title = { Text("حذف الملفات المحددة؟") },
            text = {
                Text(
                    "سيطلب Android الموافقة اللازمة لحذف $selectedCount ملف. " +
                        when {
                            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                                "في Android 10 قد تظهر موافقة منفصلة لكل ملف محمي، وإذا رفضت إحدى الموافقات سيتوقف باقي الحذف."
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                                "في Android 11 فأحدث يرسل التطبيق طلب موافقة جماعياً واحداً."
                            else ->
                                "في هذا الإصدار القديم تُستخدم صلاحية التخزين الممنوحة للتطبيق لحذف العناصر المحددة."
                        }
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = {
                        showConfirmation = false
                        val invalidUris = uniqueUriStrings.filterNot(::isMediaStoreDeleteUriString)
                        if (invalidUris.isNotEmpty() || uniqueUriStrings.isEmpty()) {
                            Toast.makeText(
                                context,
                                "تعذر الحذف: توجد عناصر ليست ملفات MediaStore صالحة",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            val uris = uniqueUriStrings.map { Uri.parse(it) }
                            isDeleting = true
                            scope.launch {
                                val deletedUris = LinkedHashSet<Uri>()
                                val failedUris = LinkedHashSet<Uri>()
                                var approvalDenied = false

                                suspend fun awaitApproval(sender: IntentSender): Boolean {
                                    val deferred = CompletableDeferred<Boolean>()
                                    pendingApproval = deferred
                                    return try {
                                        approvalLauncher.launch(
                                            IntentSenderRequest.Builder(sender).build()
                                        )
                                        deferred.await()
                                    } finally {
                                        if (pendingApproval === deferred) pendingApproval = null
                                    }
                                }

                                val safTargets = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                                    uris.mapNotNull { uri ->
                                        runCatching {
                                            readSafMediaDeleteTarget(resolver, uri)?.let { uri to it }
                                        }.getOrNull()
                                    }.toMap()
                                } else emptyMap()

                                try {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                        val request = withContext(Dispatchers.IO) {
                                            MediaStore.createDeleteRequest(resolver, uris)
                                        }
                                        if (awaitApproval(request.intentSender)) {
                                            for (uri in uris) {
                                                try {
                                                    if (mediaStoreItemExists(resolver, uri)) {
                                                        failedUris.add(uri)
                                                    } else {
                                                        deletedUris.add(uri)
                                                    }
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (_: Exception) {
                                                    failedUris.add(uri)
                                                }
                                            }
                                        } else {
                                            failedUris.addAll(uris)
                                            approvalDenied = true
                                        }
                                    } else {
                                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                                            ContextCompat.checkSelfPermission(
                                                context,
                                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                                            ) != PackageManager.PERMISSION_GRANTED
                                        ) {
                                            val permissionResult = CompletableDeferred<Boolean>()
                                            pendingPermission = permissionResult
                                            try {
                                                permissionLauncher.launch(
                                                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                                                )
                                                if (!permissionResult.await()) {
                                                    failedUris.addAll(uris)
                                                }
                                            } finally {
                                                if (pendingPermission === permissionResult) {
                                                    pendingPermission = null
                                                }
                                            }
                                        }

                                        if (failedUris.isEmpty()) {
                                            for ((index, uri) in uris.withIndex()) {
                                                val attempt = try {
                                                    deleteMediaStoreItemBeforeAndroid11(
                                                        resolver,
                                                        uri,
                                                        ::awaitApproval
                                                    )
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (_: Exception) {
                                                    DeleteAttempt.FAILED
                                                }

                                                when (attempt) {
                                                    DeleteAttempt.DELETED -> deletedUris.add(uri)
                                                    DeleteAttempt.FAILED -> failedUris.add(uri)
                                                    DeleteAttempt.APPROVAL_DENIED -> {
                                                        failedUris.add(uri)
                                                        failedUris.addAll(uris.drop(index + 1))
                                                        approvalDenied = true
                                                        break
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } catch (cancelled: CancellationException) {
                                    // A screen transition can cancel the UI coroutine after the
                                    // provider committed a delete but before its result returned.
                                    // Reconcile the batch once without cancellation before leaving.
                                    withContext(NonCancellable) {
                                        for (uri in uris) {
                                            if (uri !in deletedUris) {
                                                val stillExists = runCatching {
                                                    mediaStoreItemExists(resolver, uri)
                                                }.getOrDefault(true)
                                                if (!stillExists) deletedUris.add(uri)
                                            }
                                        }
                                        if (deletedUris.isNotEmpty()) {
                                            onRemoveDeleted(deletedUris)
                                            onDeleted()
                                        }
                                    }
                                    throw cancelled
                                } catch (error: Exception) {
                                    val unaccounted = uris.filter {
                                        it !in deletedUris && it !in failedUris
                                    }
                                    failedUris.addAll(unaccounted)
                                    Toast.makeText(
                                        context,
                                        error.localizedMessage ?: "تعذر إكمال الحذف",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } finally {
                                    pendingApproval = null
                                    pendingPermission = null
                                    isDeleting = false
                                }

                                // Android 10 can remove a MediaStore row while leaving its
                                // backing Download file on disk. Reconcile using the captured
                                // original filename/path before declaring those items deleted.
                                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                                    val orphaned = deletedUris.filter { uri ->
                                        safTargets[uri]?.let(::safTargetStillExists) == true
                                    }
                                    orphaned.forEach { uri ->
                                        deletedUris.remove(uri)
                                        failedUris.add(uri)
                                    }
                                    val fallbackTargets = failedUris.mapNotNull { uri ->
                                        safTargets[uri]?.takeIf(::safTargetStillExists)?.let { uri to it }
                                    }
                                    if (fallbackTargets.isNotEmpty()) {
                                        if (deletedUris.isNotEmpty()) {
                                            onRemoveDeleted(deletedUris)
                                            onDeleted()
                                            deletedUris.clear()
                                        }
                                        pendingSafTargets = fallbackTargets
                                        Toast.makeText(
                                            context,
                                            "اختر مجلد Download لإكمال حذف ${fallbackTargets.size} ملف متبقٍ عبر مدير ملفات Android",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        safTreeLauncher.launch(null)
                                        return@launch
                                    }
                                }

                                if (deletedUris.isNotEmpty()) {
                                    onRemoveDeleted(deletedUris)
                                    onDeleted()
                                }

                                val deletedCount = deletedUris.size
                                val failedCount = failedUris.size
                                when {
                                    failedCount == 0 && deletedCount > 0 -> {
                                        Toast.makeText(
                                            context,
                                            "تم حذف جميع الملفات المحددة ($deletedCount)",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        onClearSelection()
                                    }
                                    deletedCount > 0 -> {
                                        Toast.makeText(
                                            context,
                                            "تم حذف $deletedCount ملف، وتعذر حذف $failedCount ملف. بقيت الملفات غير المحذوفة محددة.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    approvalDenied -> {
                                        Toast.makeText(
                                            context,
                                            "أُلغيت موافقة الحذف. لم يُحذف أي ملف وبقيت العناصر محددة.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    else -> {
                                        Toast.makeText(
                                            context,
                                            "لم يُحذف أي ملف. بقيت العناصر محددة لتتمكن من إعادة المحاولة.",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                        }
                    }
                ) {
                    Text("تأكيد الحذف", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = { showConfirmation = false }
                ) { Text("تراجع") }
            }
        )
    }
}
