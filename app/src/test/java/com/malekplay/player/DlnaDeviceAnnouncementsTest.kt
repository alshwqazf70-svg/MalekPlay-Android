package com.malekplay.player

import com.malekplay.ui.player.DlnaDeviceAnnouncements
import org.junit.Assert.*
import org.junit.Test

class DlnaDeviceAnnouncementsTest {
    @Test fun screenReentryAndPlaybackUpdatesDoNotRepeatTheAnnouncement() {
        val owner = DlnaDeviceAnnouncements()
        owner.select("A")
        assertTrue(owner.consume("A"))
        owner.select("A")
        assertFalse(owner.consume("A"))
        assertFalse(owner.consume("A"))
    }

    @Test fun realDeviceChangesIncludingChangesWhileOffscreenAreAnnounced() {
        val owner = DlnaDeviceAnnouncements()
        owner.select("A")
        assertTrue(owner.consume("A"))
        owner.select("B")
        owner.select("A")
        assertTrue(owner.consume("A"))
        owner.select("B")
        assertFalse(owner.consume("A"))
        assertTrue(owner.consume("B"))
        owner.select(null)
        owner.select("B")
        assertTrue(owner.consume("B"))
        assertFalse(owner.consume("B"))
    }
}
