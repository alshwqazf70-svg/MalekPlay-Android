package com.malekplay.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAnalyticsWindowPolicyTest {

    @Test
    fun acceptsOnlyTheCurrentNonNullTimelineWindowIdentity() {
        val currentWindowUid = Any()
        assertTrue(
            VideoAnalyticsWindowPolicy.belongsToCurrentWindow(
                currentWindowUid,
                currentWindowUid
            )
        )
    }

    @Test
    fun rejectsCallbacksFromAPreviousWindowEvenWhenMediaIdsCouldBeReused() {
        assertFalse(
            VideoAnalyticsWindowPolicy.belongsToCurrentWindow(
                eventWindowUid = Any(),
                currentWindowUid = Any()
            )
        )
    }

    @Test
    fun rejectsUnknownWindowIdentityInsteadOfTreatingItAsCurrent() {
        val currentWindowUid = Any()
        assertFalse(VideoAnalyticsWindowPolicy.belongsToCurrentWindow(null, currentWindowUid))
        assertFalse(VideoAnalyticsWindowPolicy.belongsToCurrentWindow(currentWindowUid, null))
        assertFalse(VideoAnalyticsWindowPolicy.belongsToCurrentWindow(null, null))
    }
}
