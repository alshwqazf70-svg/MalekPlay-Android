package com.malekplay.testing

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Resource-backed view coverage must not change the existing suite's environment. */
@RunWith(RobolectricTestRunner::class)
class RobolectricIsolationTest {
    @Test fun ordinaryTestsRetainNoManifestDefaults() {
        assertNull(javaClass.classLoader!!.getResource("com/android/tools/test_config.properties"))
        assertEquals(21, Build.VERSION.SDK_INT)
        assertEquals(21, ApplicationProvider.getApplicationContext<android.content.Context>().applicationInfo.targetSdkVersion)
    }
}
