package com.malekplay.player.effects

data class VideoEnhancementRequest(
    val upscale: Boolean = true,
    val denoise: Boolean = true,
    val vibrance: Boolean = false
)

data class GoogleVideoEnhancementPlan(val upscaleVideo: Boolean = false, val denoiseVideo: Boolean = false) {
    val needsSession: Boolean get() = upscaleVideo || denoiseVideo
}

/** Vibrance is not exposed by Google's spatial session. Combined color/spatial requests use the internal GPU pipeline so no requested stage is silently dropped. */
object GoogleVideoEnhancementPolicy {
    fun resolve(
        adaptive: AdaptiveVideoEnhancement,
        request: VideoEnhancementRequest,
        tuning: VideoEnhancementTuning
    ): GoogleVideoEnhancementPlan {
        if (request.vibrance || !adaptive.validSource || !tuning.spatialProcessingAllowed || tuning.workloadScale < 0.6f) {
            return GoogleVideoEnhancementPlan()
        }
        return GoogleVideoEnhancementPlan(
            upscaleVideo = request.upscale && adaptive.upscaleTarget != null,
            denoiseVideo = request.denoise && adaptive.denoiseScale >= 0.20f
        )
    }
}
