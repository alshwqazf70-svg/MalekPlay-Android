package com.malekplay.player

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.malekplay.ui.player.video.isEmptyScreenshot
import com.malekplay.ui.player.video.storeScreenshot
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29], manifest = Config.NONE)
class ScreenshotStorageTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var resolver: ContentResolver
    private lateinit var provider: ImageProvider

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        resolver = context.contentResolver
        provider = ImageProvider(File(folder.root, "scoped.png"))
        provider.attachInfo(context, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
    }

    private suspend fun save(title: String = "frame"): Boolean {
        val bitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        return try {
            storeScreenshot(resolver, bitmap, title) { File(folder.root, "Pictures") }
        } finally { bitmap.recycle() }
    }

    @Test fun successfulSaveUsesTheCorrectPlatformColumns() = runBlocking {
        assertTrue(save())
        val values = provider.inserted!!
        if (Build.VERSION.SDK_INT >= 29) {
            assertEquals(1, values.getAsInteger(MediaStore.Images.Media.IS_PENDING))
            assertEquals(0, provider.published!!.getAsInteger(MediaStore.Images.Media.IS_PENDING))
            assertFalse(values.containsKey(MediaStore.Images.Media.DATA))
        } else {
            assertFalse(values.containsKey("is_pending"))
            assertFalse(values.containsKey("relative_path"))
            assertTrue(File(values.getAsString(MediaStore.Images.Media.DATA)).isFile)
            assertNull(provider.published)
        }
        assertEquals(0, provider.deletes)
    }

    @Test fun failedInsertRemovesEveryLegacyFile() = runBlocking {
        provider.failInsert = true
        assertFalse(save("a"))
        assertTrue(File(folder.root, "Pictures").listFiles().orEmpty().isEmpty())
    }

    @Test @Config(sdk = [29]) fun failedOutputAndPublishRemovePendingRows() = runBlocking {
        // Robolectric stubs openOutputStream independently of ContentProvider.openFile.
        val uri = Uri.parse("content://media/external/images/media/42")
        org.robolectric.Shadows.shadowOf(resolver).registerOutputStream(uri, object : java.io.OutputStream() {
            override fun write(value: Int) { throw java.io.IOException("disk full") }
        })
        assertFalse(save())
        assertEquals(1, provider.deletes)
        org.robolectric.Shadows.shadowOf(resolver).registerOutputStream(uri, java.io.ByteArrayOutputStream())
        provider.failPublish = true
        assertFalse(save())
        assertEquals(2, provider.deletes)
    }

    @Test fun blackAndTransparentFramesAreRejected() {
        val image = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(Color.RED)
            assertFalse(isEmptyScreenshot(image))
            image.eraseColor(Color.BLACK)
            assertTrue(isEmptyScreenshot(image))
            image.eraseColor(Color.TRANSPARENT)
            assertTrue(isEmptyScreenshot(image))
        } finally { image.recycle() }
    }

    class ImageProvider(private val file: File) : ContentProvider() {
        var inserted: ContentValues? = null
        var published: ContentValues? = null
        var deletes = 0
        var failInsert = false
        var failOpen = false
        var failPublish = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            inserted = ContentValues(values)
            return if (failInsert) null else Uri.parse("content://media/external/images/media/42")
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            published = ContentValues(values)
            return if (failPublish) 0 else 1
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int { deletes++; return 1 }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (failOpen) throw FileNotFoundException()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE)
        }
    }
}
