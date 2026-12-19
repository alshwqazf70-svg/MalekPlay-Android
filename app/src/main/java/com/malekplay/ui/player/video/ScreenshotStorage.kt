package com.malekplay.ui.player.video

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** SurfaceView.draw() commonly returns transparent/black pixels, not the video frame. */
internal fun isEmptyScreenshot(bitmap: Bitmap): Boolean {
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        if (row.any { (it ushr 24) != 0 && (it and 0x00ffffff) != 0 }) return false
    }
    return true
}

/** Every unsuccessful exit removes its row and legacy file. */
internal suspend fun storeScreenshot(
    resolver: ContentResolver,
    bitmap: Bitmap,
    safeTitle: String,
    legacyDirectory: () -> File = {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MalekPlayer")
    }
): Boolean {
    var uri: Uri? = null
    var legacyFile: File? = null
    var complete = false
    try {
        val values = ContentValues().apply { put(MediaStore.Images.Media.MIME_TYPE, "image/png") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Images.Media.DISPLAY_NAME, "$safeTitle-${System.currentTimeMillis()}.png")
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MalekPlayer")
            values.put(MediaStore.Images.Media.IS_PENDING, 1)
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val written = resolver.openOutputStream(uri)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } == true
            if (!written) return false
            currentCoroutineContext().ensureActive()
            if (resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null) <= 0) return false
        } else {
            val directory = legacyDirectory()
            if (!directory.isDirectory && !directory.mkdirs()) return false
            val file = File.createTempFile("$safeTitle-".padEnd(3, '_'), ".png", directory)
            legacyFile = file
            if (!file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }) return false
            currentCoroutineContext().ensureActive()
            values.put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            @Suppress("DEPRECATION")
            values.put(MediaStore.Images.Media.DATA, file.absolutePath)
            // Legacy MediaStore has no pending flag: insert only after the file is complete.
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        }
        complete = true
        return true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return false
    } finally {
        if (!complete) {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            legacyFile?.let { runCatching { it.delete() } }
        }
    }
}
