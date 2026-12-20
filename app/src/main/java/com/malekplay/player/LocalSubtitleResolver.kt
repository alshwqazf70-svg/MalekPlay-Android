package com.malekplay.player

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.media3.common.MimeTypes
import com.malekplay.domain.model.MediaItem as DomainMedia
import java.util.Locale

/**
 * Finds a subtitle beside a video in the same MediaStore folder.
 * Matching is deliberately conservative: exact video basename or a language
 * suffix (Movie.ar.srt / Movie.en.srt), never an unrelated file in Downloads.
 */
object LocalSubtitleResolver {
    data class Match(val uri: Uri, val mimeType: String, val language: String)
    private val supportedExtensions = setOf("srt", "ass", "ssa", "vtt")

    @Suppress("DEPRECATION") // DATA is queried only on API 23–28, never used for direct file access.
    fun findMatchingSubtitle(context: Context, video: DomainMedia): Match? {
        if (!video.isVideo) return null
        val legacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        if (legacy && (video.uri.scheme != "content" || video.uri.authority != MediaStore.AUTHORITY ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED)) return null

        var legacyVideoPath: String? = null
        // Use the real MediaStore filename, not a possibly different embedded metadata title.
        val actualVideoName = runCatching {
            context.contentResolver.query(
                video.uri,
                if (legacy) arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA)
                else arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    if (legacy) legacyVideoPath = cursor.getString(1)
                    cursor.getString(0)
                } else null
            }
        }.getOrNull().orEmpty().ifBlank { video.title }

        // Legacy scanner folderPath values are bucket identifiers, not filesystem paths.
        // Resolve the directory from the permitted MediaStore row instead of guessing it.
        val folder = if (legacy) {
            legacyVideoPath?.substringBeforeLast('/', "")
                ?.takeIf { it.startsWith('/') && it.length > 1 } ?: return null
        } else {
            video.folderPath.trim().trim('/').takeUnless { it.isBlank() || it.startsWith("bucket:") }
                ?: return null
        }
        val pathColumn = if (legacy) MediaStore.MediaColumns.DATA else MediaStore.MediaColumns.RELATIVE_PATH
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, pathColumn)
        val selection = if (legacy) "$pathColumn LIKE ? ESCAPE '\\' AND $pathColumn NOT LIKE ? ESCAPE '\\'"
            else "$pathColumn = ?"
        val selectionArgs = if (legacy) {
            val prefix = folder.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            arrayOf("$prefix/%", "$prefix/%/%")
        } else arrayOf("$folder/")
        val videoBase = basename(actualVideoName).lowercase(Locale.ROOT)
        if (videoBase.isBlank()) return null

        return runCatching {
            context.contentResolver.query(
                collection, projection, selection, selectionArgs,
                "${MediaStore.MediaColumns.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val legacyPathColumn = if (legacy) cursor.getColumnIndexOrThrow(pathColumn) else -1
                var bestId: Long? = null
                var bestExtension: String? = null
                var bestName: String? = null
                var bestScore = Int.MAX_VALUE
                while (cursor.moveToNext()) {
                    if (legacy && cursor.getString(legacyPathColumn)?.substringBeforeLast('/', "") != folder) continue
                    val name = cursor.getString(nameColumn).orEmpty()
                    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (extension !in supportedExtensions) continue
                    val score = matchingScore(videoBase, name) ?: continue
                    if (score < bestScore) {
                        bestScore = score
                        bestId = cursor.getLong(idColumn)
                        bestExtension = extension
                        bestName = name
                    }
                }
                bestId?.let { id ->
                    val uri = ContentUris.withAppendedId(collection, id)
                    val mime = when (bestExtension) {
                        "srt" -> MimeTypes.APPLICATION_SUBRIP
                        "ass", "ssa" -> MimeTypes.TEXT_SSA
                        "vtt" -> MimeTypes.TEXT_VTT
                        else -> return@let null
                    }
                    Match(uri, mime, languageFor(videoBase, bestName.orEmpty()))
                }
            }
        }.getOrNull()
    }

    private fun basename(name: String): String =
        name.substringAfterLast('/').substringBeforeLast('.', name).trim()

    private fun languageFor(videoBase: String, subtitleName: String): String {
        val subtitleBase = basename(subtitleName).lowercase(Locale.ROOT)
        val suffix = subtitleBase.removePrefix(videoBase)
            .trimStart('.', ' ', '_', '-', '[', '(')
        val token = suffix.takeWhile { it.isLetter() }
        return when (token) {
            "ar", "ara", "arabic" -> "ar"
            "en", "eng", "english" -> "en"
            "fr", "fre", "fra", "french" -> "fr"
            "es", "spa", "spanish" -> "es"
            "de", "ger", "deu", "german" -> "de"
            "it", "ita", "italian" -> "it"
            "tr", "tur", "turkish" -> "tr"
            "ru", "rus", "russian" -> "ru"
            else -> "und"
        }
    }

    private fun extensionPriority(extension: String): Int = when (extension) {
        "srt" -> 0
        "ass" -> 1
        "ssa" -> 2
        "vtt" -> 3
        else -> 10
    }

    internal fun matchingScore(videoTitleOrBase: String, subtitleName: String): Int? {
        val videoBase = basename(videoTitleOrBase).lowercase(Locale.ROOT)
        val extension = subtitleName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (videoBase.isBlank() || extension !in supportedExtensions) return null
        val subtitleBase = basename(subtitleName).lowercase(Locale.ROOT)
        val nameScore = when {
            subtitleBase == videoBase -> 0
            subtitleBase.startsWith("$videoBase.") -> 1
            subtitleBase.startsWith("$videoBase ") -> 2
            else -> return null
        }
        return nameScore * 10 + extensionPriority(extension)
    }
}
