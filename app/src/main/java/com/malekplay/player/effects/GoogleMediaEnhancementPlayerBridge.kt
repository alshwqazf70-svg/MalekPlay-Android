package com.malekplay.player.effects

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.RequiresApi
import com.malekplay.R
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.atomic.AtomicLong

/**
 * Routes a local Media3 player's decoded frames through Google's enhancement surface.
 *
 * PlayerView continues to own the visible SurfaceView and its subtitle overlay. Only the
 * player's video output is temporarily redirected to the enhancement input Surface; the
 * enhancement session writes its output into the original SurfaceView surface.
 *
 * This bridge is deliberately limited to clear, local, unrotated video on a local playback
 * route. It never runs beside the existing OpenGL enhancement chain.
 */
enum class GoogleMediaEnhancementState {
    DISABLED,
    WAITING_FOR_VIDEO,
    CHECKING_DEVICE,
    INSTALL_REQUIRED,
    INSTALLING,
    WAITING_FOR_FIRST_FRAME,
    ACTIVE,
    INTERNAL_GPU_WAITING_FOR_FIRST_FRAME,
    INTERNAL_GPU_ACTIVE,
    ADAPTIVE_IDLE,
    UNSUPPORTED,
    FAILED
}

@RequiresApi(Build.VERSION_CODES.R)
@UnstableApi
class GoogleMediaEnhancementPlayerBridge(
    context: Context,
    private val player: Player,
    private val surfaceView: SurfaceView,
    private val request: VideoEnhancementRequest = VideoEnhancementRequest(),
    private val profile: VideoEnhancementProfile = VideoEnhancementProfile.BALANCED,
    private val listener: Listener
) : AutoCloseable {

    interface Listener {
        fun onStateChanged(state: GoogleMediaEnhancementState, progress: Int = 0, message: String? = null)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private var enabled = false
    private var closed = false
    private var backend: GoogleMediaEnhancementSurfaceBackend? = null
    private var originalSurface: Surface? = null
    private var routedInputSurface: Surface? = null
    private var activeItemKey: String? = null
    private var activeWidth = 0
    private var activeHeight = 0
    private var activeRotationDegrees = 0
    private var activePixelWidthHeightRatio = 1f
    private var retryBlocked = false
    private var blockedPlan: GoogleVideoEnhancementPlan? = null
    private var blockedPresentationSize: Pair<Int, Int>? = null
    private var activePlan: GoogleVideoEnhancementPlan? = null
    private var activePresentationSize: Pair<Int, Int>? = null
    private val powerManager = appContext.getSystemService(android.os.PowerManager::class.java)
    private val thermalListener = android.os.PowerManager.OnThermalStatusChangedListener { refreshPolicy() }
    private val layoutListener = android.view.View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (r - l != or - ol || b - t != ob - ot) refreshPolicy()
    }
    // set when the user accepted the model download dialog while no backend
    // existed yet (model check still in flight), so a later backend created by
    // scheduleStart() must start the download instead of silently dropping it.
    private var moduleInstallApproved = false

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            // A newly created output surface is a fresh opportunity after a prior
            // surface/session failure; do not leave the bridge permanently retry-blocked.
            clearRetryBlock()
            scheduleStart()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            refreshPolicy()
            val current = holder.surface
            if (backend != null && originalSurface !== current) {
                // A recreated output surface invalidates the old Google session.
                clearRetryBlock()
                releaseBackend(restoreOutput = false)
                scheduleStart()
                return
            }
            // PlayerView may re-attach its holder during a size/format callback.
            // Re-assert the enhancement input after PlayerView's own callback runs.
            val input = routedInputSurface
            if (input != null && current.isValid) {
                mainHandler.post {
                    if (!closed && enabled && routedInputSurface === input && input.isValid &&
                        player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)
                    ) {
                        runCatching { player.setVideoSurface(input) }
                            .onFailure { publish(GoogleMediaEnhancementState.FAILED, message = it.message) }
                    }
                }
            } else {
                scheduleStart()
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            releaseBackend(restoreOutput = false)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            clearRetryBlock()
            releaseBackend(restoreOutput = true)
            scheduleStart()
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            val hasSelectedVideo = tracks.groups.any {
                it.type == C.TRACK_TYPE_VIDEO && it.isSelected
            }
            if (!hasSelectedVideo && backend != null) {
                releaseBackend(restoreOutput = true)
                publish(GoogleMediaEnhancementState.WAITING_FOR_VIDEO)
                return
            }
            clearRetryBlock()
            scheduleStart()
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            clearRetryBlock()
            if (backend != null && (
                    videoSize.width != activeWidth ||
                        videoSize.height != activeHeight ||
                        videoSize.unappliedRotationDegrees != activeRotationDegrees ||
                        kotlin.math.abs(
                            videoSize.pixelWidthHeightRatio - activePixelWidthHeightRatio
                        ) > 0.001f
                    )
            ) {
                // Google sessions are dimensioned at creation and do not support a
                // changed rotation or pixel aspect ratio; rebuild instead of stretching.
                releaseBackend(restoreOutput = true)
            }
            scheduleStart()
        }

        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
            if (deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) {
                blockRetry()
                releaseBackend(restoreOutput = true)
                publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_remote_playback))
            } else {
                clearRetryBlock()
                scheduleStart()
            }
        }
    }

    init {
        player.addListener(playerListener)
        surfaceView.holder.addCallback(surfaceCallback)
        surfaceView.addOnLayoutChangeListener(layoutListener)
        runCatching {
            powerManager?.addThermalStatusListener(
                androidx.core.content.ContextCompat.getMainExecutor(appContext), thermalListener
            )
        }
    }

    private fun resolvePlan(): GoogleVideoEnhancementPlan {
        val memory = appContext.getSystemService(android.app.ActivityManager::class.java)
        val tuning = VideoEnhancementPolicy.resolve(
            profile, Build.VERSION.SDK_INT, memory?.isLowRamDevice == true, memory?.memoryClass ?: 256,
            runCatching { powerManager?.currentThermalStatus }.getOrNull()
        )
        val size = player.videoSize
        val format = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }
                ?.let { group.getTrackFormat(it) } }
        val adaptive = VideoEnhancementPolicy.adapt(
            size.width, size.height, surfaceView.width, surfaceView.height, tuning,
            format?.averageBitrate ?: -1, format?.frameRate ?: -1f
        )
        return GoogleVideoEnhancementPolicy.resolve(adaptive, request, tuning)
    }

    private fun refreshPolicy() {
        if (closed || !enabled) return
        val box = surfaceView.width to surfaceView.height
        if (backend != null && (resolvePlan() != activePlan || activePresentationSize != box)) {
            releaseBackend(restoreOutput = true)
        }
        // A layout or thermal callback is not a new opportunity to retry a hard
        // rejection. Clearing the latch unconditionally here rebuilt a backend for
        // an unsupported device, a network source, non-square pixels or a failed
        // session on every layout pass, re-running the whole check and spamming
        // failures. The latch is only dropped when the inputs that produced the
        // decision change; surface, track and video-size events clear it directly.
        if (retryBlocked && !policyChanged(box)) return
        clearRetryBlock()
        scheduleStart()
    }

    /** True when the plan or presentation box differs from the one that was rejected. */
    private fun policyChanged(box: Pair<Int, Int>): Boolean {
        val rejectedPlan = blockedPlan ?: return true
        val rejectedBox = blockedPresentationSize ?: return true
        if (box != rejectedBox) return true
        return resolvePlan() != rejectedPlan
    }

    /** Remembers why we stopped, so a no-op layout pass cannot retry the same decision. */
    private fun blockRetry() {
        retryBlocked = true
        blockedPlan = runCatching { resolvePlan() }.getOrNull()
        blockedPresentationSize = surfaceView.width to surfaceView.height
    }

    private fun clearRetryBlock() {
        retryBlocked = false
        blockedPlan = null
        blockedPresentationSize = null
    }

    fun setEnabled(value: Boolean) {
        if (closed || enabled == value) return
        enabled = value
        clearRetryBlock()
        if (value) {
            publish(GoogleMediaEnhancementState.WAITING_FOR_VIDEO)
            scheduleStart()
        } else {
            releaseBackend(restoreOutput = true)
            publish(GoogleMediaEnhancementState.DISABLED)
        }
    }

    /** Call only after the user explicitly approves the additional Google model download. */
    fun installModule() {
        if (closed || !enabled) return
        moduleInstallApproved = true
        val activeBackend = backend
        if (activeBackend == null) {
            // No session exists yet (support/module check still running). Remember
            // the approval; startIfReady() forwards it once a backend is created.
            // Without this the confirm button did nothing and the dialog could
            // never download the model.
            publish(GoogleMediaEnhancementState.CHECKING_DEVICE)
            scheduleStart()
            return
        }
        publish(GoogleMediaEnhancementState.INSTALLING, 0)
        activeBackend.installModule()
    }

    private fun scheduleStart() {
        if (!closed) mainHandler.post { startIfReady() }
    }

    private fun startIfReady() {
        if (closed || !enabled || retryBlocked || backend != null) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            blockRetry()
            publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_android_requirement))
            return
        }
        if (!player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) {
            blockRetry()
            publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_surface_routing_unavailable))
            return
        }
        if (player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) {
            blockRetry()
            publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_local_only))
            return
        }

        val localConfiguration = player.currentMediaItem?.localConfiguration
        val uri = localConfiguration?.uri
        if (localConfiguration == null || uri == null ||
            localConfiguration.drmConfiguration != null
        ) {
            blockRetry()
            publish(
                GoogleMediaEnhancementState.UNSUPPORTED,
                message = appContext.getString(R.string.player_google_ai_clear_source_required)
            )
            return
        }
        val sourceScheme = uri.scheme?.lowercase()
        if (sourceScheme != "file" && sourceScheme != "content") {
            // Network URI sources (HTTP/HTTPS/SMB or local DLNA streams) that
            // still decode on this device use the internal GPU fallback.
            blockRetry()
            publish(
                GoogleMediaEnhancementState.UNSUPPORTED,
                message = appContext.getString(R.string.player_google_ai_source_scheme_unsupported, sourceScheme ?: appContext.getString(R.string.player_google_ai_unknown_scheme))
            )
            return
        }

        val selectedVideo = player.currentTracks.groups.any { group ->
            group.type == C.TRACK_TYPE_VIDEO && group.isSelected
        }
        val videoSize = player.videoSize
        if (!selectedVideo || videoSize.width <= 0 || videoSize.height <= 0) {
            publish(GoogleMediaEnhancementState.WAITING_FOR_VIDEO)
            return
        }
        if (videoSize.unappliedRotationDegrees != 0 ||
            kotlin.math.abs(videoSize.pixelWidthHeightRatio - 1f) > 0.001f
        ) {
            blockRetry()
            publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_geometry_unsupported))
            return
        }

        val output = surfaceView.holder.surface
        if (!output.isValid) {
            publish(GoogleMediaEnhancementState.WAITING_FOR_VIDEO)
            return
        }

        val plan = resolvePlan()
        if (!plan.needsSession) {
            publish(GoogleMediaEnhancementState.ADAPTIVE_IDLE)
            return
        }

        val itemKey = uri.toString()
        val request = generation.incrementAndGet()
        activeItemKey = itemKey
        activeWidth = videoSize.width
        activeHeight = videoSize.height
        activeRotationDegrees = videoSize.unappliedRotationDegrees
        activePixelWidthHeightRatio = videoSize.pixelWidthHeightRatio
        activePlan = plan
        activePresentationSize = surfaceView.width to surfaceView.height
        originalSurface = output
        publish(GoogleMediaEnhancementState.CHECKING_DEVICE)

        val created = try {
            GoogleMediaEnhancementSurfaceBackend(
                context = appContext,
                width = videoSize.width,
                height = videoSize.height,
                outputSurface = output,
                upscaleVideo = plan.upscaleVideo,
                denoiseVideo = plan.denoiseVideo,
                toneMap = false,
                listener = object : GoogleMediaEnhancementSurfaceBackend.Listener {
                    override fun onReady(inputSurface: Surface) {
                        mainHandler.post {
                            if (!isCurrent(request)) return@post
                            if (!output.isValid) {
                                fail(request, appContext.getString(R.string.player_google_ai_original_surface_lost))
                                return@post
                            }
                            if (!inputSurface.isValid) {
                                fail(request, appContext.getString(R.string.player_google_ai_input_surface_invalid))
                                return@post
                            }
                            if (!player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) {
                                fail(request, appContext.getString(R.string.player_google_ai_surface_routing_unavailable))
                                return@post
                            }
                            // Register the routed surface before changing the player so
                            // every partial failure can restore the original output surface.
                            routedInputSurface = inputSurface
                            try {
                                player.setVideoSurface(inputSurface)
                                publish(GoogleMediaEnhancementState.WAITING_FOR_FIRST_FRAME)
                            } catch (error: Throwable) {
                                fail(request, appContext.getString(R.string.player_google_ai_route_failed))
                            }
                        }
                    }

                    override fun onFirstFrameProcessed(timestampNs: Long) {
                        mainHandler.post {
                            if (isCurrent(request)) publish(GoogleMediaEnhancementState.ACTIVE)
                        }
                    }

                    override fun onModuleInstallRequired() {
                        mainHandler.post {
                            if (!isCurrent(request)) return@post
                            if (moduleInstallApproved) {
                                // The user already confirmed the download while the
                                // device/module check was still running.
                                publish(GoogleMediaEnhancementState.INSTALLING, 0)
                                val active = backend ?: return@post
                                active.installModule()
                            } else {
                                publish(GoogleMediaEnhancementState.INSTALL_REQUIRED)
                            }
                        }
                    }

                    override fun onModuleInstallProgress(progress: Int) {
                        mainHandler.post {
                            if (isCurrent(request)) publish(GoogleMediaEnhancementState.INSTALLING, progress)
                        }
                    }

                    override fun onModuleInstalled() {
                        mainHandler.post {
                            if (isCurrent(request)) {
                                moduleInstallApproved = false
                                publish(GoogleMediaEnhancementState.CHECKING_DEVICE)
                                backend?.start()
                            }
                        }
                    }

                    override fun onModuleInstallCancelled() {
                        mainHandler.post {
                            if (isCurrent(request)) publish(GoogleMediaEnhancementState.INSTALL_REQUIRED)
                        }
                    }

                    override fun onUnsupported() {
                        mainHandler.post {
                            if (isCurrent(request)) {
                                blockRetry()
                                releaseBackend(restoreOutput = true)
                                publish(GoogleMediaEnhancementState.UNSUPPORTED, message = appContext.getString(R.string.player_google_ai_device_unsupported))
                            }
                        }
                    }

                    override fun onFailure(reason: String) {
                        mainHandler.post { fail(request, reason) }
                    }
                }
            )
        } catch (error: Throwable) {
            // The surface/key fields were already published for this attempt; drop
            // them so the next attempt cannot read a stale item identity.
            releaseBackend(restoreOutput = true)
            blockRetry()
            publish(GoogleMediaEnhancementState.FAILED, message = appContext.getString(R.string.player_google_ai_initialization_failed))
            return
        }
        if (!isCurrent(request)) {
            created.close()
            return
        }
        backend = created
        created.start()
    }

    private fun fail(request: Long, reason: String) {
        if (!isCurrent(request)) return
        blockRetry()
        releaseBackend(restoreOutput = true)
        publish(GoogleMediaEnhancementState.FAILED, message = reason)
    }

    private fun isCurrent(request: Long): Boolean {
        if (closed || !enabled || generation.get() != request) return false
        val currentUri = player.currentMediaItem?.localConfiguration?.uri?.toString()
        return activeItemKey == currentUri
    }

    private fun releaseBackend(restoreOutput: Boolean) {
        // A backend is being torn down; a pending approval must not be replayed
        // against an unrelated later session (for example after a video change).
        moduleInstallApproved = false
        generation.incrementAndGet()
        val input = routedInputSurface
        val output = originalSurface
        if (input != null) {
            runCatching {
                if (restoreOutput && output?.isValid == true &&
                    player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)
                ) {
                    player.setVideoSurface(output)
                } else if (player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) {
                    player.clearVideoSurface(input)
                }
            }
        }
        routedInputSurface = null
        originalSurface = null
        backend?.close()
        backend = null
        activeItemKey = null
        activeWidth = 0
        activeHeight = 0
        activeRotationDegrees = 0
        activePixelWidthHeightRatio = 1f
        activePlan = null
        activePresentationSize = null
    }

    private fun publish(state: GoogleMediaEnhancementState, progress: Int = 0, message: String? = null) {
        // UNSUPPORTED is a normal capability decision (non-local route, DRM,
        // non-square pixels, older device, unknown source scheme), not a fault.
        // Recording it as a failure made the diagnostics panel report a broken
        // pipeline for every ordinary playlist fallback. Only real errors are
        // recorded here; the state message stays the actionable summary.
        if (state == GoogleMediaEnhancementState.FAILED) {
            VideoEnhancementMetrics.recordFailure(
                "google_media_enhancement",
                IllegalStateException(message ?: state.name)
            )
        }
        if (!closed) listener.onStateChanged(state, progress.coerceIn(0, 100), message)
    }

    override fun close() {
        if (closed) return
        enabled = false
        releaseBackend(restoreOutput = true)
        closed = true
        surfaceView.removeOnLayoutChangeListener(layoutListener)
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        player.removeListener(playerListener)
        surfaceView.holder.removeCallback(surfaceCallback)
    }
}
