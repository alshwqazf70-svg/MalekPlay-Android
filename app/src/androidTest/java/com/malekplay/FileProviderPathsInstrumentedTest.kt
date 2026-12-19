package com.malekplay

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileProviderPathsInstrumentedTest {
    @Test fun onlyCacheFilesCanReceiveProviderUris() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, File(context.cacheDir, "subtitle.srt"))
        assertEquals("content", uri.scheme)
        for (file in listOf(
            File(context.filesDir, "private.dat"),
            File(context.cacheDir, "../shared_prefs/malekplay_family.xml"),
            File(context.getExternalFilesDir(null), "private.mp4"),
            File("/storage/emulated/0/Movies/movie.mp4")
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(context, authority, file)
            }
        }
    }
}
