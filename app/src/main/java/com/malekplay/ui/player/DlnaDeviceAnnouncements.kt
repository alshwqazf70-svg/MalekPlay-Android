package com.malekplay.ui.player

/** ViewModel-owned selection history survives composable disposal/re-entry. */
internal class DlnaDeviceAnnouncements {
    private var selectedId: String? = null
    private var selectionGeneration = 0L
    private var announcedGeneration = -1L
    private var lastAnnouncedId: String? = null

    fun select(id: String?) {
        if (selectedId != id) {
            selectedId = id
            selectionGeneration++
        }
    }

    fun consume(id: String): Boolean {
        if (selectedId != id ||
            (lastAnnouncedId == id && announcedGeneration == selectionGeneration)
        ) return false
        lastAnnouncedId = id
        announcedGeneration = selectionGeneration
        return true
    }
}
