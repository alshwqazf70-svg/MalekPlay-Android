package com.malekplay.player

import com.malekplay.ui.player.video.screenshotSafeTitle
import org.junit.Assert.*
import org.junit.Test

class ScreenshotFileNameTest {
    @Test fun preservesArabicAndOtherUnicodeLettersAndNumbers() {
        assertEquals("الحلقة ١٢ - اختبار_2026", screenshotSafeTitle("الحلقة ١٢ - اختبار_2026"))
        assertEquals("日本語 café", screenshotSafeTitle("日本語 café"))
    }

    @Test fun rejectsTraversalSeparatorsControlsAndDirectionOverrides() {
        val safe = screenshotSafeTitle("../فيلم\\جزء\u0000\n\r\t\u202E:؟*<>|\u2066")
        assertEquals("فيلمجزء", safe)
        assertFalse(safe.contains('/'))
        assertFalse(safe.contains('\\'))
        assertTrue(safe.none { Character.isISOControl(it) })
        assertEquals("frame", screenshotSafeTitle("../\\\n\u202E"))
    }

    @Test fun lengthLimitDoesNotSplitSupplementaryUnicodeLetters() {
        assertEquals(48, screenshotSafeTitle("ع".repeat(100)).length)
        val supplementary = String(Character.toChars(0x10400))
        val safe = screenshotSafeTitle(supplementary.repeat(60))
        assertEquals(48, safe.codePointCount(0, safe.length))
        assertEquals(supplementary.repeat(48), safe)
        assertEquals("frame", screenshotSafeTitle(" ".repeat(60)))
    }
}
