package com.malekplay.player

/**
 * Rejects analytics events whose timeline window is no longer the active
 * playback window. A null UID is deliberately treated as unknown, not current.
 */
internal object VideoAnalyticsWindowPolicy {
    fun belongsToCurrentWindow(eventWindowUid: Any?, currentWindowUid: Any?): Boolean {
        return eventWindowUid != null &&
            currentWindowUid != null &&
            eventWindowUid == currentWindowUid
    }
}
