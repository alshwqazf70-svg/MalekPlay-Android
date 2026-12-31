package com.malekplay.player.effects

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoEnhancementMetricsTest {
    @Test fun onlySuccessfulShaderDrawsIncreaseProcessedCountAndFailureSurvivesRecovery() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordFailure("denoise", IllegalStateException("shader failed"))
        assertEquals(0L, VideoEnhancementMetrics.snapshot().processedDraws)

        VideoEnhancementMetrics.recordProcessed("denoise", 1_000L)
        val snapshot = VideoEnhancementMetrics.snapshot()
        assertEquals(1L, snapshot.processedDraws)
        assertEquals("denoise", snapshot.lastEffectName)
        assertEquals(1_000L, snapshot.lastPresentationTimeUs)
        assertEquals("IllegalStateException: shader failed", snapshot.lastFailure)
        VideoEnhancementMetrics.reset()
        val reset = VideoEnhancementMetrics.snapshot()
        assertEquals(null, reset.lastFailure)
        assertEquals(0L, reset.configureCalls)
        assertEquals(0L, reset.drawFrameCalls)
        assertEquals(0L, reset.drawFrameSuccesses)
        assertEquals(0L, reset.lastDrawSubmissionDurationNanos)
        assertEquals(0L, reset.averageDrawSubmissionDurationNanos)
        assertEquals(0L, reset.maxDrawSubmissionDurationNanos)
        assertEquals("not_started", reset.lastPipelineStage)
    }

    @Test fun playbackSessionResetKeepsConfigurationOfPersistentMedia3Shader() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordProgramCreated()
        VideoEnhancementMetrics.recordConfigured(1920, 1080)
        VideoEnhancementMetrics.recordDrawFrameEntered()
        VideoEnhancementMetrics.recordDrawFrameSucceeded(1_250_000L)
        VideoEnhancementMetrics.recordPipelineProcessed(
            denoise = true,
            detail = true,
            presentationTimeUs = 33_000L
        )

        VideoEnhancementMetrics.resetPlaybackSession()
        val reset = VideoEnhancementMetrics.snapshot()
        assertEquals(1L, reset.programCreations)
        assertEquals(1L, reset.configureCalls)
        assertEquals(1920, reset.lastConfiguredWidth)
        assertEquals(1080, reset.lastConfiguredHeight)
        assertEquals(0L, reset.drawFrameCalls)
        assertEquals(0L, reset.drawFrameSuccesses)
        assertEquals(0L, reset.processedDraws)
        assertEquals("configured", reset.lastPipelineStage)

        // The same Media3 program continues drawing without a second configure().
        VideoEnhancementMetrics.recordDrawFrameEntered()
        VideoEnhancementMetrics.recordDrawFrameSucceeded()
        assertEquals(1L, VideoEnhancementMetrics.snapshot().configureCalls)
        assertEquals(1L, VideoEnhancementMetrics.snapshot().drawFrameSuccesses)
    }

    @Test fun failureDiagnosticsRetainNestedMedia3CauseChain() {
        VideoEnhancementMetrics.reset()
        val root = IllegalArgumentException("EGL context creation failed")
        val wrapped = IllegalStateException("VideoFrameProcessor failed", root)

        VideoEnhancementMetrics.recordFailure("media3_video_frame_processing", wrapped)

        assertEquals(
            "IllegalStateException: VideoFrameProcessor failed <- IllegalArgumentException: EGL context creation failed",
            VideoEnhancementMetrics.snapshot().lastFailure
        )
        assertEquals(
            "failed:media3_video_frame_processing",
            VideoEnhancementMetrics.snapshot().lastPipelineStage
        )
    }

    @Test fun renderedOutputConfirmationIsTrackedSeparatelyFromShaderDrawSuccess() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordDrawFrameEntered()
        VideoEnhancementMetrics.recordDrawFrameSucceeded()
        assertEquals(0L, VideoEnhancementMetrics.snapshot().renderedFirstFrames)

        VideoEnhancementMetrics.recordRenderedFirstFrame("test-surface", 12_345L)
        val snapshot = VideoEnhancementMetrics.snapshot()
        assertEquals(1L, snapshot.drawFrameSuccesses)
        assertEquals(1L, snapshot.renderedFirstFrames)
        assertEquals("String", snapshot.lastRenderedOutputType)
        assertEquals(12_345L, snapshot.lastRenderedFirstFrameTimeMs)

        VideoEnhancementMetrics.reset()
        assertEquals(0L, VideoEnhancementMetrics.snapshot().renderedFirstFrames)
        assertEquals("none", VideoEnhancementMetrics.snapshot().lastRenderedOutputType)
        assertEquals(-1L, VideoEnhancementMetrics.snapshot().lastRenderedFirstFrameTimeMs)
    }

    @Test fun pipelineStagesAreCountedIndependently() {
        VideoEnhancementMetrics.reset()
        val creationsBefore = VideoEnhancementMetrics.snapshot().programCreations
        VideoEnhancementMetrics.recordProgramCreated()
        VideoEnhancementMetrics.recordConfigured(1920, 1080)
        VideoEnhancementMetrics.recordDrawFrameEntered()
        VideoEnhancementMetrics.recordDrawFrameSucceeded()
        val snapshot = VideoEnhancementMetrics.snapshot()
        assertEquals(creationsBefore + 1L, snapshot.programCreations)
        assertEquals(1L, snapshot.configureCalls)
        assertEquals(1L, snapshot.drawFrameCalls)
        assertEquals(1L, snapshot.drawFrameSuccesses)
        assertEquals(1920, snapshot.lastConfiguredWidth)
        assertEquals(1080, snapshot.lastConfiguredHeight)
        assertEquals("draw_frame_succeeded", snapshot.lastPipelineStage)
        assertEquals(0L, snapshot.processedDraws)
        VideoEnhancementMetrics.reset()
        assertEquals(creationsBefore + 1L, VideoEnhancementMetrics.snapshot().programCreations)
    }

    @Test fun drawSubmissionTimingIsTrackedWithoutClaimingGpuExecutionTime() {
        VideoEnhancementMetrics.reset()
        VideoEnhancementMetrics.recordDrawFrameSucceeded(1_250_000L)
        VideoEnhancementMetrics.recordDrawFrameSucceeded(2_750_000L)
        val snapshot = VideoEnhancementMetrics.snapshot()
        assertEquals(2_750_000L, snapshot.lastDrawSubmissionDurationNanos)
        assertEquals(2_000_000L, snapshot.averageDrawSubmissionDurationNanos)
        assertEquals(2_750_000L, snapshot.maxDrawSubmissionDurationNanos)
    }
}
