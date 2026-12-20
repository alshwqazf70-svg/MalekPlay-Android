package com.malekplay.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hierynomus.msdtyp.FileTime
import net.schmizz.sshj.common.Base64Decoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

/** Run on API 23/24 as well as current Android; JVM tests cannot verify D8 rewriting. */
@RunWith(AndroidJUnit4::class)
class LegacyNetworkApisInstrumentedTest {
    @Test fun sshjBase64AndSmbjTimeApisAreDesugared() {
        assertArrayEquals(byteArrayOf(1, 2, 3), Base64Decoder.decode("AQID"))
        val instant = Instant.ofEpochMilli(1700000000000L)
        assertEquals(instant, FileTime.fromInstant(instant).toInstant())
    }
}
