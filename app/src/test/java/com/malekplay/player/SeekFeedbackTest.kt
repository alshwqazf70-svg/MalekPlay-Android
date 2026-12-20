package com.malekplay.player

import com.malekplay.ui.player.components.formatSeekSeconds
import java.text.NumberFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class SeekFeedbackTest {
    @Test fun subSecondDistancesRemainVisibleAndExact() {
        assertEquals("0.5", formatSeekSeconds(500, Locale.US))
        assertEquals("0.001", formatSeekSeconds(1, Locale.US))
        assertEquals("4.2", formatSeekSeconds(4_200, Locale.US))
        assertEquals("10", formatSeekSeconds(10_000, Locale.US))
    }

    @Test fun decimalSeparatorAndDigitsFollowTheUiLocale() {
        val arabic = Locale.forLanguageTag("ar")
        assertEquals(NumberFormat.getNumberInstance(arabic).format(0.5), formatSeekSeconds(500, arabic))
        assertEquals("0,5", formatSeekSeconds(500, Locale.FRANCE))
    }
}
