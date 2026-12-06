package com.malekplay.ui.components

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.util.ArrayDeque

/**
 * Exact-match SAF fallback for Android 10 MediaStore rows whose backing file
 * survived a provider delete. Never deletes by a fuzzy title or filename alone.
 */
internal data class SafMediaDeleteTarget(
    val displayName: String,
    val relativePath: String,
    val absolutePath: String
)

internal suspend fun readSafMediaDeleteTarget(
    resolver: ContentResolver,
    uri: Uri
): SafMediaDeleteTarget? {
    if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) return null
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DATA
        )
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@withContext null
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
            if (nameIndex < 0 || dataIndex < 0) return@withContext null
            val name = cursor.getString(nameIndex)?.trim().orEmpty()
            val absolute = cursor.getString(dataIndex)?.trim().orEmpty()
            val relative = if (pathIndex >= 0) cursor.getString(pathIndex).orEmpty() else ""
            // Without RELATIVE_PATH we cannot safely distinguish same-named files
            // in different folders, so do not offer a filename-only fallback.
            if (name.isBlank() || absolute.isBlank() || relative.isBlank()) null
            else SafMediaDeleteTarget(name, relative, absolute)
        }
    }
}

internal fun safTargetStillExists(target: SafMediaDeleteTarget): Boolean =
    runCatching { File(target.absolutePath).exists() }.getOrDefault(true)

/**
 * Searches only beneath the user-selected tree. The full relative folder path
 * and exact display name must match before DocumentsContract.deleteDocument()
 * is called. Directory traversal is bounded to avoid pathological providers.
 */
internal suspend fun deleteExactSafMediaTarget(
    resolver: ContentResolver,
    tree: Uri,
    target: SafMediaDeleteTarget
): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    runCatching {
        val treeDocumentId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = treeDocumentId.substringAfterLast(':').substringAfterLast('/')
        val relativeParts = target.relativePath
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() }
            .toMutableList()
        if (relativeParts.firstOrNull()?.equals(rootName, ignoreCase = true) == true) {
            relativeParts.removeAt(0)
        }
        val expectedFolders = relativeParts
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocumentId)
        data class Node(val uri: Uri, val folders: List<String>, val depth: Int)
        val queue = ArrayDeque<Node>()
        queue.add(Node(rootUri, emptyList(), 0))
        val visited = HashSet<String>()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (!visited.add(node.uri.toString()) || node.depth > 8) continue
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getDocumentId(node.uri)
            )
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idCol < 0 || nameCol < 0 || mimeCol < 0) return@use
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol).orEmpty()
                    val mime = cursor.getString(mimeCol).orEmpty()
                    val child = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        queue.add(Node(child, node.folders + name, node.depth + 1))
                    } else if (
                        name == target.displayName &&
                        node.folders.size == expectedFolders.size &&
                        node.folders.zip(expectedFolders).all { (actual, expected) ->
                            actual.equals(expected, ignoreCase = true)
                        }
                    ) {
                        return@withContext DocumentsContract.deleteDocument(resolver, child)
                    }
                }
            } ?: return@withContext false
        }
        false
    }.getOrDefault(false)
}
