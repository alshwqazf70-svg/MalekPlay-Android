package com.malekplay.player

/**
 * Guard-rail for the GPU (video frame processor) failure path.
 *
 * When Media3 fails inside the effect pipeline it raises
 * `ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED` (7000) or
 * `ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED` (7001). The renderer converts the
 * failure into a *player* error, so playback stops dead even though the
 * hardware surface path itself is perfectly healthy — the only broken part is
 * the optional shader chain the user had switched on.
 *
 * Recovery is therefore: drop the GPU chain, rebuild the plain hardware surface
 * and resume at the same position. That is only safe once per item, and only
 * while enhancement was actually attached; otherwise the player would walk into
 * an endless prepare/fail loop and burn the battery for nothing.
 *
 * All the arithmetic below is pure so it can be unit tested without a device.
 */
internal object GpuFailureRecoveryPolicy {

    /** Media3 codes that mean "the optional video frame processor broke". */
    fun isGpuPipelineFailure(errorCode: Int): Boolean =
        errorCode == VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
            errorCode == VIDEO_FRAME_PROCESSING_FAILED

    /** Mirrors androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED. */
    const val VIDEO_FRAME_PROCESSOR_INIT_FAILED = 7000

    /** Mirrors androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED. */
    const val VIDEO_FRAME_PROCESSING_FAILED = 7001

    /**
     * A retry is allowed only when the GPU chain was the suspected cause and
     * this media item has not already been retried.
     */
    fun shouldAttemptRecovery(
        errorCode: Int,
        gpuPipelineWasActive: Boolean,
        alreadyRetriedForThisItem: Boolean
    ): Boolean = isGpuPipelineFailure(errorCode) &&
        gpuPipelineWasActive &&
        !alreadyRetriedForThisItem

    /**
     * Where to resume after the effect graph was torn down.
     *
     * Resuming at 0 would throw away the viewer's position; resuming at the exact
     * failing frame risks failing again on the same frame. Step back a little,
     * but never before the start and never past the known duration.
     */
    fun recoveryPositionMs(
        positionMs: Long,
        durationMs: Long,
        rewindMs: Long = REWIND_BEFORE_RETRY_MS
    ): Long {
        val safePosition = positionMs.coerceAtLeast(0L)
        val rewound = (safePosition - rewindMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        return if (durationMs > 0L) rewound.coerceAtMost(durationMs) else rewound
    }

    /** 750 ms is short enough to feel like a seam, long enough to skip a bad frame. */
    const val REWIND_BEFORE_RETRY_MS = 750L

    /**
     * User-facing explanation. Never include codec/renderer internals or file
     * paths: the viewer only needs to know playback continued without the GPU
     * effect and that they can switch it back on.
     */
    fun userMessage(playbackRecovered: Boolean): String = if (playbackRecovered) {
        "تعذّر تشغيل تحسين الصورة بالمعالج الرسومي، فأُوقف تلقائياً واستُكمل الفيديو من نفس الموضع. " +
            "يمكنك إعادة تشغيل التحسين من لوحة تحسين الفيديو."
    } else {
        "تعذّر تشغيل هذا الفيديو بعد إيقاف تحسين الصورة بالمعالج الرسومي. " +
            "جرّب صيغة أخرى أو أوقف التحسين لهذا الفيديو."
    }
}
