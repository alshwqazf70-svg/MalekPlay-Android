package com.malekplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun recoveryMessageNeverLeaksInternals() {
        val recovered = GpuFailureRecoveryPolicy.userMessage(playbackRecovered = true)
        val failed = GpuFailureRecoveryPolicy.userMessage(playbackRecovered = false)

        assertTrue(recovered.isNotBlank())
        assertTrue(failed.isNotBlank())
        assertFalse(recovered.contains("7000"))
        assertFalse(recovered.contains("MediaCodec"))
        assertFalse(recovered.contains("content://"))
        assertFalse(failed.contains("content://"))
    }
}
