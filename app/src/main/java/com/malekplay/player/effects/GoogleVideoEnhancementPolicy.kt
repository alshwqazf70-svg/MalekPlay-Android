package com.malekplay.player.effects

data class VideoEnhancementRequest(
    val upscale: Boolean = true,
    val denoise: Boolean = true,
    val vibrance: Boolean = true
)

data class GoogleVideoEnhancementPlan(val upscaleVideo: Boolean = false, val denoiseVideo: Boolean = false) {
    val needsSession: Boolean get() = upscaleVideo || denoiseVideo
}

/** Google's binary options cannot express light filter strengths; skip unnecessary sessions. */
object GoogleVideoEnhancementPolicy {
    fun resolve(
        adaptive: AdaptiveVideoEnhancement,
        request: VideoEnhancementRequest,
        tuning: VideoEnhancementTuning
    ): GoogleVideoEnhancementPlan {
        if (!adaptive.validSource || !tuning.spatialProcessingAllowed || tuning.workloadScale < 0.6f) {
            return GoogleVideoEnhancementPlan()
        }
        return GoogleVideoEnhancementPlan(
            upscaleVideo = request.upscale && adaptive.upscaleTarget != null,
            denoiseVideo = request.denoise && adaptive.denoiseScale >= 0.20f
        )
    }
}
