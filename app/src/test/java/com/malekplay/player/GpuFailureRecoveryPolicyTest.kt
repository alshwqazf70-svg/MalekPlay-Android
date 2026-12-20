package com.malekplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GPU (video frame processor) failure recovery guards.
 *
 * The service used to record the failure and stop: Media3 keeps the error in
 * the renderer, so the picture stayed dead until the viewer backed out. These
 * tests pin the safety rails around the new one-shot recovery so it can never
 * turn into a prepare/fail loop or a battery drain.
 */
class GpuFailureRecoveryPolicyTest {

    @Test fun recognisesOnlyGpuPipelineErrors() {
        assertTrue(GpuFailureRecoveryPolicy.isGpuPipelineFailure(7000))
        assertTrue(GpuFailureRecoveryPolicy.isGpuPipelineFailure(7001))
        assertFalse(GpuFailureRecoveryPolicy.isGpuPipelineFailure(4001))
        assertFalse(GpuFailureRecoveryPolicy.isGpuPipelineFailure(0))
    }

    @Test fun recoversOnlyWhileTheGpuChainWasActuallyAttached() {
        assertTrue(
            GpuFailureRecoveryPolicy.shouldAttemptRecovery(
                errorCode = 7000,
                gpuPipelineWasActive = true,
                alreadyRetriedForThisItem = false
            )
        )
        // A plain decoder failure must not tear down effects that were never in
        // use; that would replace the real error with a fake one.
        assertFalse(
            GpuFailureRecoveryPolicy.shouldAttemptRecovery(
                errorCode = 7000,
                gpuPipelineWasActive = false,
                alreadyRetriedForThisItem = false
            )
        )
    }

    @Test fun neverRetriesTheSameItemTwice() {
        assertFalse(
            GpuFailureRecoveryPolicy.shouldAttemptRecovery(
                errorCode = 7001,
                gpuPipelineWasActive = true,
                alreadyRetriedForThisItem = true
            )
        )
    }

    @Test fun ignoresNonGpuErrorsEvenWhenEffectsAreActive() {
        assertFalse(
            GpuFailureRecoveryPolicy.shouldAttemptRecovery(
                errorCode = 4001,
                gpuPipelineWasActive = true,
                alreadyRetriedForThisItem = false
            )
        )
    }

    @Test fun recoveryResumesNearTheFailingFrameNotAtTheStart() {
        assertEquals(
            119_250L,
            GpuFailureRecoveryPolicy.recoveryPositionMs(positionMs = 120_000L, durationMs = 600_000L)
        )
    }

    @Test fun recoveryNeverGoesNegativeOrPastTheDuration() {
        assertEquals(
            0L,
            GpuFailureRecoveryPolicy.recoveryPositionMs(positionMs = 200L, durationMs = 600_000L)
        )
        assertEquals(
            600_000L,
            GpuFailureRecoveryPolicy.recoveryPositionMs(positionMs = 900_000L, durationMs = 600_000L)
        )
        // Unknown duration (live/streaming) keeps the rewound position as is.
        assertEquals(
            9_250L,
            GpuFailureRecoveryPolicy.recoveryPositionMs(positionMs = 10_000L, durationMs = 0L)
        )
    }

    @Test fun eachOutcomeMapsToItsOwnLocalisedResource() {
        // The explanation must come from resources so it follows the app locale
        // (a Kotlin literal showed Arabic to English users as well).
        assertNotEquals(
            GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = true),
            GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = false)
        )
        assertEquals(
            com.malekplay.R.string.player_gpu_recovery_success,
            GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = true)
        )
        assertEquals(
            com.malekplay.R.string.player_gpu_recovery_failed,
            GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = false)
        )
    }

    @Test fun bothExplanationsResolveToRealResources() {
        // The unit-test classpath carries compiled resource *ids*, not the merged
        // resource table (Robolectric is configured without includeAndroidResources),
        // so this pins that both ids exist and are distinct. The text itself lives
        // in values/strings.xml and values-ar/strings.xml, where `lint` enforces
        // that neither locale is missing a translation.
        val recovered = GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = true)
        val failed = GpuFailureRecoveryPolicy.userMessageRes(playbackRecovered = false)

        assertNotEquals(0, recovered)
        assertNotEquals(0, failed)
        assertNotEquals(recovered, failed)
    }
}
