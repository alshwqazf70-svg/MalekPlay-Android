package com.malekplay.ui.components

import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.malekplay.data.deletion.LocalMediaDeletionCoordinator
import com.malekplay.data.deletion.resolveMediaDeletionCoordinator
import com.malekplay.domain.model.MediaItem

/** Accept only canonical audio/video MediaStore item URIs with a numeric row ID. */
internal fun isMediaStoreDeleteUriString(value: String): Boolean {
    if (value.isBlank() || value.any { it.isWhitespace() }) return false

    // java.net.URI is deliberately used here instead of android.net.Uri: this policy is
    // exercised by plain JVM unit tests where Android framework Uri methods are stubbed.
    val parsed = runCatching { java.net.URI(value) }.getOrNull() ?: return false
    if (!parsed.scheme.equals("content", ignoreCase = true) ||
        !parsed.rawAuthority.equals(MediaStore.AUTHORITY, ignoreCase = true) ||
        parsed.rawQuery != null || parsed.rawFragment != null
    ) return false

    val segments = parsed.rawPath
        ?.split('/')
        ?.filter { it.isNotEmpty() }
        ?: return false
    if (segments.size != 4) return false
    if (!segments[0].equals("external", ignoreCase = true) &&
        !segments[0].equals("external_primary", ignoreCase = true) &&
        !segments[0].matches(Regex("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}"))
    ) return false
    if (!(segments[1].equals("video", ignoreCase = true) ||
          segments[1].equals("audio", ignoreCase = true))) return false
    return segments[2].equals("media", ignoreCase = true) &&
        segments[3].toLongOrNull()?.let { it > 0L } == true
}

/** Preserve the original selection order while removing duplicates and invalid URI strings. */
internal fun distinctMediaStoreDeleteUriStrings(values: List<String>): List<String> =
    values.filter(::isMediaStoreDeleteUriString).distinct()


/**
 * Multi-file deletion bar for selection mode across Videos, Music, Library, and Local Folders.
 *
 * Delegates execution to [com.malekplay.data.deletion.MediaDeletionCoordinator] on an
 * ActivityResultRegistry-backed application scope so:
 * - Recomposition, `AnimatedContent`, `produceState`, or `ContentObserver` emissions never
 *   drop `IntentSender` callbacks or cancel the deletion job.
 * - Duplicates, stale URIs, mixed audio+video folders, SD-card volumes, and OEM Recycle Bin
 *   (`IS_TRASHED = 1` on single-ID URIs) are handled accurately with physical disk verification.
 */
@Composable
fun MediaBulkDeleteBar(
    mediaItems: List<MediaItem>,
    onDeleted: () -> Unit,
    onClearSelection: () -> Unit,
    modifier: Modifier = Modifier,
    onDeletedUris: (Set<Uri>) -> Unit = {},
    onRemoveDeleted: (Set<Uri>) -> Unit = {}
) {
    val context = LocalContext.current
    val coordinator = LocalMediaDeletionCoordinator.current
        ?: remember(context) { resolveMediaDeletionCoordinator(context) }
    val isDeleting by coordinator.isDeleting.collectAsStateWithLifecycle()

    val latestOnDeleted by rememberUpdatedState(onDeleted)
    val latestOnClearSelection by rememberUpdatedState(onClearSelection)
    val latestOnDeletedUris by rememberUpdatedState(onDeletedUris)
    val latestOnRemoveDeleted by rememberUpdatedState(onRemoveDeleted)

    val distinctItems = remember(mediaItems) {
        mediaItems.distinctBy { it.uri.toString() }
    }
    var dialogSnapshot by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var showConfirmation by remember { mutableStateOf(false) }

    if (distinctItems.isEmpty() && !showConfirmation && !isDeleting) return

    val visibleCount = if (distinctItems.isNotEmpty()) distinctItems.size else dialogSnapshot.size
    if (visibleCount > 0) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
            tonalElevation = 2.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "حذف دائم من الجهاز ($visibleCount)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = {
                        if (!isDeleting && distinctItems.isNotEmpty()) {
                            dialogSnapshot = distinctItems
                            showConfirmation = true
                        }
                    },
                    enabled = !isDeleting && distinctItems.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onError
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.DeleteForever,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(if (isDeleting) "جاري الحذف…" else "حذف المحدد")
                }
            }
        }
    }

    if (showConfirmation && dialogSnapshot.isNotEmpty()) {
        val count = dialogSnapshot.size
        AlertDialog(
            onDismissRequest = { if (!isDeleting) showConfirmation = false },
            title = { Text("تأكيد الحذف الجماعي") },
            text = {
                Text(
                    "هل تريد حذف $count ملف من وحدة تخزين الجهاز نهائيًا؟ " +
                        "سيتم التحقق من إزالة جميع الملفات فعليًا من ذاكرة الجهاز ولن يمكن التراجع عن ذلك."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = {
                        val targets = dialogSnapshot
                        showConfirmation = false
                        val deletableTargets = targets.filter { item ->
                            (item.uri.scheme.equals("content", ignoreCase = true) &&
                                item.uri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true)) ||
                                item.uri.scheme.equals("file", ignoreCase = true)
                        }
                        if (deletableTargets.isEmpty()) {
                            Toast.makeText(
                                context,
                                "الحذف المباشر متاح لملفات مكتبة الهاتف فقط",
                                Toast.LENGTH_LONG
                            ).show()
                            return@TextButton
                        }
                        coordinator.launchDeleteWithFeedback(deletableTargets) { result ->
                            if (result.deletedCount > 0) {
                                latestOnDeletedUris(result.deletedUris)
                                latestOnRemoveDeleted(result.deletedUris)
                            }
                            if (result.allDeleted && deletableTargets.size == targets.size) {
                                latestOnClearSelection()
                                latestOnDeleted()
                            } else if (result.deletedCount > 0) {
                                latestOnDeleted()
                            }
                        }
                    }
                ) {
                    Text(
                        "حذف نهائي",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = { showConfirmation = false }
                ) {
                    Text("إلغاء")
                }
            }
        )
    }
}
