package com.malekplay.player.effects

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts successful custom GPU shader draws. Media3 does not expose an internal
 * Lanczos draw counter, so Lanczos is reported as pipeline submission separately.
 */
object VideoEnhancementMetrics {
    private val processedDraws = AtomicLong(0L)
    private val drawsByEffect = ConcurrentHashMap<String, AtomicLong>()

    @Volatile private var lastEffectName = "none"
    @Volatile private var lastPresentationTimeUs = -1L
    @Volatile private var lastFailure: String? = null
    private val programCreations = AtomicLong(0L)
    private val configureCalls = AtomicLong(0L)
    private val drawFrameCalls = AtomicLong(0L)
    private val drawFrameSuccesses = AtomicLong(0L)
    private val totalDrawSubmissionDurationNanos = AtomicLong(0L)
    private val maxDrawSubmissionDurationNanos = AtomicLong(0L)
    @Volatile private var lastDrawSubmissionDurationNanos = 0L
    @Volatile private var lastConfiguredWidth = 0
    @Volatile private var lastConfiguredHeight = 0
    @Volatile private var lastPipelineStage = "not_started"
    private val renderedFirstFrames = AtomicLong(0L)
    @Volatile private var lastRenderedOutputType = "none"
    @Volatile private var lastRenderedFirstFrameTimeMs = -1L

    fun recordProgramCreated() {
        programCreations.incrementAndGet()
        lastPipelineStage = "program_created"
    }

    fun recordConfigured(width: Int, height: Int) {
        lastConfiguredWidth = width
        lastConfiguredHeight = height
        configureCalls.incrementAndGet()
        lastPipelineStage = "configured"
    }

    /** Records Media3 confirming that a decoded frame reached its configured output. */
    fun recordRenderedFirstFrame(output: Any?, renderTimeMs: Long) {
        renderedFirstFrames.incrementAndGet()
        lastRenderedOutputType = output?.javaClass?.simpleName ?: "unknown"
        lastRenderedFirstFrameTimeMs = renderTimeMs
    }

    fun recordDrawFrameEntered() {
        drawFrameCalls.incrementAndGet()
        lastPipelineStage = "draw_frame_entered"
    }

    /** CPU-side GL command submission time; this is not a GPU execution timer. */
    fun recordDrawFrameSucceeded(submissionDurationNanos: Long = 0L) {
        drawFrameSuccesses.incrementAndGet()
        val duration = submissionDurationNanos.coerceAtLeast(0L)
        lastDrawSubmissionDurationNanos = duration
        totalDrawSubmissionDurationNanos.addAndGet(duration)
        // Use the long-standing CAS API: AtomicLong.accumulateAndGet is not
        // available on every Android release supported by this app (minSdk 23).
        var observedMaximum = maxDrawSubmissionDurationNanos.get()
        while (duration > observedMaximum &&
            !maxDrawSubmissionDurationNanos.compareAndSet(observedMaximum, duration)
        ) {
            observedMaximum = maxDrawSubmissionDurationNanos.get()
        }
        lastPipelineStage = "draw_frame_succeeded"
    }

    fun recordProcessed(effectName: String, presentationTimeUs: Long) {
        lastEffectName = effectName
        lastPresentationTimeUs = presentationTimeUs
        // Preserve the most recent failure until an explicit reset. A later
        // successful frame proves recovery, but must not erase evidence of an
        // intermittent shader failure from the diagnostics snapshot.
        processedDraws.incrementAndGet()
        val counter = drawsByEffect[effectName] ?: run {
            val candidate = AtomicLong(0L)
            drawsByEffect.putIfAbsent(effectName, candidate) ?: candidate
        }
        counter.incrementAndGet()
    }

    /** Counts one physical shader draw while attributing its active logical stages. */
    fun recordPipelineProcessed(
        denoise: Boolean,
        detail: Boolean,
        presentationTimeUs: Long
    ) {
        lastEffectName = when {
            denoise && detail -> "enhancement_pipeline_denoise_detail"
            denoise -> "enhancement_pipeline_denoise"
            detail -> "enhancement_pipeline_detail"
            else -> "enhancement_pipeline"
        }
        lastPresentationTimeUs = presentationTimeUs
        processedDraws.incrementAndGet()
        if (denoise) incrementEffectCounter("spatial_denoise")
        if (detail) incrementEffectCounter("detail_sharpen")
    }

    private fun incrementEffectCounter(effectName: String) {
        val counter = drawsByEffect[effectName] ?: run {
            val candidate = AtomicLong(0L)
            drawsByEffect.putIfAbsent(effectName, candidate) ?: candidate
        }
        counter.incrementAndGet()
    }

    fun recordFailure(effectName: String, error: Throwable) {
        lastEffectName = effectName
        lastPipelineStage = "failed:$effectName"
        // Media3 often wraps the EGL/GL exception in VideoFrameProcessingException.
        // Keep the causal chain so the diagnostics show the actionable low-level cause.
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = error
        while (current != null && chain.size < 4) {
            val cause = current
            if (chain.any { it === cause }) break
            chain += cause
            current = cause.cause
        }
        lastFailure = chain.joinToString(" <- ") { cause ->
            val message = cause.message.orEmpty()
                .replace('\n', ' ')
                .replace('\r', ' ')
                .take(96)
            if (message.isBlank()) cause.javaClass.simpleName
            else "${cause.javaClass.simpleName}: $message"
        }.take(240)
    }

    fun snapshot(): Snapshot = Snapshot(
        processedDraws = processedDraws.get(),
        denoiseDraws = drawsByEffect["spatial_denoise"]?.get() ?: 0L,
        detailDraws = drawsByEffect["detail_sharpen"]?.get() ?: 0L,
        lastEffectName = lastEffectName,
        lastPresentationTimeUs = lastPresentationTimeUs,
        lastFailure = lastFailure,
        programCreations = programCreations.get(),
        configureCalls = configureCalls.get(),
        drawFrameCalls = drawFrameCalls.get(),
        drawFrameSuccesses = drawFrameSuccesses.get(),
        lastDrawSubmissionDurationNanos = lastDrawSubmissionDurationNanos,
        averageDrawSubmissionDurationNanos = if (drawFrameSuccesses.get() == 0L) 0L else
            totalDrawSubmissionDurationNanos.get() / drawFrameSuccesses.get(),
        maxDrawSubmissionDurationNanos = maxDrawSubmissionDurationNanos.get(),
        lastConfiguredWidth = lastConfiguredWidth,
        lastConfiguredHeight = lastConfiguredHeight,
        lastPipelineStage = lastPipelineStage,
        renderedFirstFrames = renderedFirstFrames.get(),
        lastRenderedOutputType = lastRenderedOutputType,
        lastRenderedFirstFrameTimeMs = lastRenderedFirstFrameTimeMs
    )

    /**
     * Resets per-media-item frame statistics while retaining process-lifetime
     * GL program/configuration facts. Media3 may keep the same shader program
     * configured across item transitions, so clearing configureCalls or the
     * last configured dimensions here would falsely report an unconfigured
     * shader while drawFrame() continues to run.
     */
    fun resetPlaybackSession() {
        resetFrameStatistics(preserveConfiguration = true)
    }

    /** Full reset reserved for isolated tests and explicit diagnostics teardown. */
    fun reset() {
        resetFrameStatistics(preserveConfiguration = false)
    }

    private fun resetFrameStatistics(preserveConfiguration: Boolean) {
        processedDraws.set(0L)
        drawsByEffect.clear()
        lastEffectName = "none"
        lastPresentationTimeUs = -1L
        lastFailure = null
        drawFrameCalls.set(0L)
        drawFrameSuccesses.set(0L)
        totalDrawSubmissionDurationNanos.set(0L)
        maxDrawSubmissionDurationNanos.set(0L)
        lastDrawSubmissionDurationNanos = 0L
        lastPipelineStage = if (preserveConfiguration && configureCalls.get() > 0L) {
            "configured"
        } else {
            "not_started"
        }
        renderedFirstFrames.set(0L)
        lastRenderedOutputType = "none"
        lastRenderedFirstFrameTimeMs = -1L
        if (!preserveConfiguration) {
            configureCalls.set(0L)
            lastConfiguredWidth = 0
            lastConfiguredHeight = 0
        }
    }

    data class Snapshot(
        val processedDraws: Long,
        val denoiseDraws: Long,
        val detailDraws: Long,
        val lastEffectName: String,
        val lastPresentationTimeUs: Long,
        val lastFailure: String?,
        val programCreations: Long,
        val configureCalls: Long,
        val drawFrameCalls: Long,
        val drawFrameSuccesses: Long,
        val lastDrawSubmissionDurationNanos: Long,
        val averageDrawSubmissionDurationNanos: Long,
        val maxDrawSubmissionDurationNanos: Long,
        val lastConfiguredWidth: Int,
        val lastConfiguredHeight: Int,
        val lastPipelineStage: String,
        val renderedFirstFrames: Long,
        val lastRenderedOutputType: String,
        val lastRenderedFirstFrameTimeMs: Long
    )
}
