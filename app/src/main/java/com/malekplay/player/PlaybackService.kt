package com.malekplay.player

import androidx.annotation.StringRes
import android.app.ActivityManager
import android.app.PendingIntent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.PowerManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.Context
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Effect
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import com.malekplay.MainActivity
import com.malekplay.R
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.RemoteCastPlayer
import com.malekplay.player.cast.CastMediaHttpServer
import com.malekplay.player.cast.LocalMediaBridgeRegistry
import com.malekplay.player.cast.WebCastRegistry
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.malekplay.core.ui.util.DecoderInfo
import androidx.media3.effect.LanczosResample
import com.malekplay.player.effects.VideoEnhancementCapRecoveryPolicy
import com.malekplay.player.effects.VideoEnhancementProfile
import com.malekplay.player.effects.VideoEnhancementPolicy
import com.malekplay.player.effects.VideoEnhancementStage
import com.malekplay.player.effects.VideoEnhancementMetrics
import com.malekplay.player.effects.VideoEnhancementPipelineEffect
import com.malekplay.player.effects.VideoEnhancementPipelineConfig
import com.malekplay.player.effects.VideoUpscaleTargetPolicy
import com.malekplay.player.effects.VideoUpscaleTarget
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.buildWithAssSupport
import io.github.peerless2012.ass.media.render.AssVideoEffectRegistry
import io.github.peerless2012.ass.media.type.AssRenderType
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import androidx.media3.session.MediaSessionService
import com.malekplay.player.audio.AudioEffectsController
import com.malekplay.network.NetworkCredentialVault
import com.malekplay.network.NetworkProfileStore
import com.malekplay.data.repository.MediaRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import com.malekplay.network.NetworkProtocol
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.LinkedHashMap
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Owns the single ExoPlayer instance and its MediaSession.
 *
 * Keeping playback in a service means audio survives Activity rotation, the
 * Recents swipe and leaving the app entirely — the same model MX Player uses.
 */
@UnstableApi
@AndroidEntryPoint
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var localExoPlayer: ExoPlayer? = null
    private var assHandler: AssHandler? = null
    // ExoPlayer is application-looper confined; every enhancement toggle is read
    // and written on that same thread so a burst of dropped frames or a thermal
    // event cannot race a user command.
    @Volatile private var videoUpscalingEnabled = false
    @Volatile private var videoNoiseReductionEnabled = false
    @Volatile private var videoVibranceEnabled = false
    @Volatile private var videoAiBoostEnabled = false
    @Volatile private var videoEnhancementBypassed = false
    @Volatile private var videoCustomTuning = false
    private var customDenoiseStrength = VideoEnhancementProfile.BALANCED.denoiseStrength
    private var customDetailStrength = VideoEnhancementProfile.BALANCED.detailStrength
    private var customContrastBoost = VideoEnhancementProfile.BALANCED.contrastBoost
    private var customVibranceStrength = VideoEnhancementProfile.BALANCED.vibranceStrength
    private var lastEffectiveProfile = VideoEnhancementProfile.BALANCED
    private var lastDowngradeReason: String? = null
    // Denoise runs on decoded source pixels; detail enhancement runs after optional upscaling.
    private var videoDenoisePipeline: VideoEnhancementPipelineEffect? = null
    private var videoEnhancementPipeline: VideoEnhancementPipelineEffect? = null
    private var videoEnhancementPipelineAttached = false
    @Volatile private var videoEffectsBridgeAttached = false
    @Volatile private var videoLanczosSubmitted = false
    @Volatile private var videoLowResBoost = 0f
    private var appliedLanczosEffect = false
    private var appliedLanczosTarget: Pair<Int, Int>? = null
    // Remembered so a transient 0x0 VideoSize report cannot silently drop the
    // upscale stage from an otherwise working chain.
    private var lastResolvedLanczosTarget: VideoUpscaleTarget? = null
    @Volatile private var videoLanczosSkipReason: String? = null
    private var lastAppliedEnhancementSignature: String? = null
    private var appliedEnhancementStages = 0
    private var lastObservedVideoTrackSignature: String? = null
    @Volatile private var lastRendererFrameCount = 0L
    /** Latest width/height reported by the video decoder; survives a 0x0 player.videoSize. */
    @Volatile private var decodedVideoSize: Pair<Int, Int>? = null
    @Volatile private var activeVideoDecoderName: String? = null
    @Volatile private var videoDecoderGeneration = 0L
    @Volatile private var lastVideoDecoderError: String? = null
    private var decoderRecoveryRetriedMediaId: String? = null
    private var displayRotationCallback: ComponentCallbacks? = null
    private val playerLooperHandlers = HashMap<Looper, Handler>()
    private var enhancementSurfaceSize: Pair<Int, Int>? = null
    private var hasPresentationObserver = false
    private var enhancementPresentationSize: Pair<Int, Int>? = null
    private var enhancementOutputDisplaySize: Pair<Int, Int>? = null
    @Volatile private var lastAverageProcessingOffsetUs = 0L
    @Volatile private var droppedVideoFramesTotal = 0L
    private var lastVideoProcessingLogAtMs = 0L
    private var videoEnhancementProfile = VideoEnhancementProfile.BALANCED
    @Volatile private var performanceQualityCap: VideoEnhancementProfile? = null
    // Timestamp of the last cap change; kept for diagnostics and log context.
    @Volatile private var performanceQualityCapSetAtMs = 0L
    @Volatile private var lastDroppedFrameBurstAtMs = 0L
    private var performanceCapRecoveryJob: Job? = null
    // GPU (video frame processor) failure recovery. A Media3 effect-pipeline
    // failure kills the whole player even though the plain hardware surface is
    // healthy, so the shader chain is torn down once per item and playback is
    // resumed from the same position. The id guard prevents a retry loop.
    private var gpuRecoveryRetriedMediaId: String? = null
    @Volatile private var gpuRecoveryCount = 0
    @Volatile private var gpuRecoveryMessage: String? = null
    private val gpuRecovery = PendingGpuRecovery()
    private var thermalPowerManager: PowerManager? = null
    private var thermalStatusListener: PowerManager.OnThermalStatusChangedListener? = null
    private var castMediaHttpServer: CastMediaHttpServer? = null
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private lateinit var profileStore: NetworkProfileStore
    private lateinit var credentialVault: NetworkCredentialVault
    private lateinit var networkProfilesPreferences: SharedPreferences
    @Volatile private var cachedWebDavProfiles: List<com.malekplay.network.NetworkProfile>? = null
    private val profilePreferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "profiles") cachedWebDavProfiles = null
    }

    @Inject
    lateinit var mediaRepository: MediaRepository

    @Inject
    lateinit var audioEffectsController: AudioEffectsController

    @Inject
    lateinit var activePlaybackDeletionBridge: ActivePlaybackDeletionBridge

    // ExoPlayer is application-looper confined; read its state on Main and let
    // MediaRepository switch to IO for database/preferences work.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sleepTimer = ServiceSleepTimer(
        serviceScope,
        android.os.SystemClock::elapsedRealtime,
        publish = { state ->
            mediaSession?.let { session ->
                session.setSessionExtras(Bundle(session.sessionExtras).apply {
                    putLong(PlaybackSleepTimer.KEY_REMAINING_MS, state.remainingMs)
                    putBoolean(PlaybackSleepTimer.KEY_END_OF_ITEM, state.endOfItem)
                })
            }
        },
        pause = { mediaSession?.player?.pause() }
    )
    private var progressJob: Job? = null
    // Keep the newest queued checkpoint so service shutdown can drain pending writes.
    private var lastProgressSaveJob: Job? = null
    private var lastCountedMediaId: String? = null
    private val playbackMetadataById = LinkedHashMap<String, PlaybackMetadata>(MAX_CACHED_PLAYBACK_METADATA, 0.75f, true)
    private val progressSaveMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        // Once playback is paused/stopped, immediately leave foreground mode so
        // Android allows the user to swipe the media notification away. Active
        // playback remains foreground and keeps its notification as expected.
        setForegroundServiceTimeoutMs(0L)
        setShowNotificationForIdlePlayer(
            MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER
        )
        profileStore = NetworkProfileStore(this)
        credentialVault = NetworkCredentialVault(this)
        networkProfilesPreferences = getSharedPreferences("malekplay_network_profiles", Context.MODE_PRIVATE)
        networkProfilesPreferences.registerOnSharedPreferenceChangeListener(profilePreferencesListener)
        val sharedPlaybackDataSourceFactory = buildDataSourceFactory()

        // Install the software ten-band PCM equalizer in the real Media3 audio path.
        // Float output is disabled intentionally because the processor currently
        // guarantees lossless pass-through only for decoded PCM16 samples.
        // buildWithAssSupport wraps this factory, preserving ASS/SSA rendering.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParameters: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
                    .setAudioProcessors(arrayOf(audioEffectsController.softwareEqualizerProcessor))
                    .build()
            }
        }.setEnableDecoderFallback(true)

        registerAudioOutputObserver()
        registerDisplayRotationObserver()

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .buildWithAssSupport(
                context = this,
                renderType = AssRenderType.EFFECTS_OPEN_GL,
                dataSourceFactory = sharedPlaybackDataSourceFactory,
                extractorsFactory = DefaultExtractorsFactory()
                    // Constant-bitrate MP3/ADTS sources without Xing/VBRI headers were
                    // not seekable, so long tracks could only restart from the beginning.
                    .setConstantBitrateSeekingEnabled(true),
                renderersFactory = renderersFactory,
                assHandlerCallback = { handler -> assHandler = handler }
            )

        // CastPlayer wraps the existing ASS-capable ExoPlayer. MediaController,
        // notification controls and the video UI now share one local/remote Player.
        // The bridge starts lazily only when a local file is handed to a Cast receiver.
        // It exposes tokenized, seekable LAN URLs rather than leaking content:// URIs.
        localExoPlayer = player
        // Create the mutable GPU shader holders lazily in memory only. Do not
        // attach them to ExoPlayer until the user manually enables video
        // enhancement so normal playback keeps the zero-copy hardware surface
        // path and does not consume GPU or battery.
        videoDenoisePipeline = VideoEnhancementPipelineEffect()
        videoEnhancementPipeline = VideoEnhancementPipelineEffect()
        videoEnhancementPipelineAttached = false
        videoEffectsBridgeAttached = false

        // Bind audio effects directly to the service-owned ExoPlayer session;
        // the UI listener is a secondary observer, not the only attachment path.
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                audioEffectsController.attach(audioSessionId)
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Media3 routes VideoFrameProcessor initialization/draw failures through
                // Player.Listener after PlaybackVideoGraphWrapper -> VideoSink. Capture only
                // these GPU-path failures so diagnostics do not mislabel unrelated playback
                // or decoder errors as enhancement failures.
                val gpuFailure = error.errorCode ==
                    androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                    error.errorCode ==
                    androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
                if (gpuFailure) {
                    VideoEnhancementMetrics.recordFailure(
                        "media3_video_frame_processing",
                        error
                    )
                    Log.e(TAG, "Media3 video frame processing failed", error)
                    // Recording the failure was not enough: the renderer keeps the
                    // error, so the viewer was left on a dead picture until they
                    // backed out. Stop dead on the *player* looper (delay 0 simply
                    // queues it after the current dispatch) and then recover.
                    runOnPlayerLooper { scheduleGpuFailureRecovery(error.errorCode) }
                }
                val decoderFailure = DecoderPlaybackErrorPolicy.isDecoderFailure(
                    errorCode = error.errorCode,
                    errorCodeName = error.errorCodeName,
                    causes = generateSequence(error.cause) { it.cause }.take(6)
                )
                if (decoderFailure) {
                    lastVideoDecoderError = error.errorCodeName
                    publishDecoderState()
                    runOnPlayerLooper { scheduleDecoderFailureRecovery() }
                }
            }
        })
        // Re-evaluate GPU quality whenever Android reports a thermal-state change.
        // Android 6-9 simply use the static low-RAM / memory-class safeguards.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(PowerManager::class.java)?.let { powerManager ->
                val listener = PowerManager.OnThermalStatusChangedListener {
                    runOnPlayerLooper {
                        if (hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
                    }
                }
                thermalPowerManager = powerManager
                thermalStatusListener = listener
                powerManager.addThermalStatusListener(
                    androidx.core.content.ContextCompat.getMainExecutor(this),
                    listener
                )
            }
        }
        val mediaBridge = CastMediaHttpServer(this, sharedPlaybackDataSourceFactory)
        castMediaHttpServer = mediaBridge
        LocalMediaBridgeRegistry.attach(mediaBridge)
        WebCastRegistry.attachServiceFactory(this, sharedPlaybackDataSourceFactory)
        val remotePlayer = RemoteCastPlayer.Builder(this)
            .setMediaItemConverter(CastMediaHttpServer.BridgeMediaItemConverter(mediaBridge))
            .build()
        val castPlayer = CastPlayer.Builder(this)
            .setLocalPlayer(player)
            .setRemotePlayer(remotePlayer)
            .build()

        castPlayer.addListener(progressListener)
        castPlayer.addListener(videoEffectRouteListener)
        player.addListener(localVideoEffectListener)
        player.addAnalyticsListener(enhancementAnalyticsListener)
        mediaSession = MediaSession.Builder(this, castPlayer)
            .setCallback(videoEffectSessionCallback)
            .setSessionActivity(buildSessionActivityIntent())
            .build()
        activePlaybackDeletionBridge.attach(castPlayer, player)
        serviceScope.launch(Dispatchers.IO) {
            DecoderInfo.cachePlatformCodecClassifications()
            runOnPlayerLooper {
                if (activeVideoDecoderName != null) publishDecoderState()
            }
        }
    }

    /** Tracks connected output types so the equalizer UI can explain route changes. */
    /**
     * Keeps the enhancement geometry in sync with the display rotation.
     *
     * The window box changes when the user rotates the phone, and the display
     * magnification (how far the frame is stretched) changes with it. Without
     * this callback the shader kept boosting for the previous orientation until
     * the next item transition.
     */
    private fun registerDisplayRotationObserver() {
        runCatching {
            val callback = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    if (!hasAnyVideoEnhancementEnabled()) return
                    runOnPlayerLooper { applyVideoEnhancements() }
                }

                override fun onLowMemory() = Unit
            }
            displayRotationCallback = callback
            registerComponentCallbacks(callback)
        }.onFailure { error ->
            Log.w(TAG, "Could not register the display rotation observer", error)
        }
    }

    private fun registerAudioOutputObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        audioManager = manager
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                publishAvailableAudioOutputs(manager)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                publishAvailableAudioOutputs(manager)
            }
        }
        audioDeviceCallback = callback
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        publishAvailableAudioOutputs(manager)
    }

    private fun publishAvailableAudioOutputs(manager: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val labels = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ->
                    getString(R.string.player_equalizer_route_speaker)
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                    getString(R.string.player_equalizer_route_wired)
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                    getString(R.string.player_equalizer_route_bluetooth)
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET ->
                    getString(R.string.player_equalizer_route_usb)
                else -> null
            }
        }.distinct()
        // AudioManager reports connected/available outputs, not necessarily the
        // currently selected route. The UI deliberately labels this as availability.
        audioEffectsController.updateOutputRoute(
            labels.takeIf { it.isNotEmpty() }?.joinToString(" • ")
                ?: getString(R.string.player_equalizer_route_none)
        )
    }

    private fun unregisterAudioOutputObserver() {
        val manager = audioManager
        val callback = audioDeviceCallback
        if (manager != null && callback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { manager.unregisterAudioDeviceCallback(callback) }
        }
        audioDeviceCallback = null
        audioManager = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onDestroy() {
        sleepTimer.close()
        progressJob?.cancel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalStatusListener?.let { listener ->
                runCatching { thermalPowerManager?.removeThermalStatusListener(listener) }
            }
        }
        thermalStatusListener = null
        thermalPowerManager = null
        gpuRecovery.close()
        displayRotationCallback?.let { callback ->
            runCatching { unregisterComponentCallbacks(callback) }
        }
        displayRotationCallback = null
        val finalSave = saveCurrentProgress() ?: lastProgressSaveJob
        assHandler?.release()
        assHandler = null
        mediaSession?.run {
            activePlaybackDeletionBridge.detach(player)
            player.removeListener(progressListener)
            player.removeListener(videoEffectRouteListener)
            localExoPlayer?.removeListener(localVideoEffectListener)
            localExoPlayer?.removeAnalyticsListener(enhancementAnalyticsListener)
            localExoPlayer?.let(AssVideoEffectRegistry::detach)
            player.release()
            release()
        }
        mediaSession = null
        localExoPlayer = null
        disableAllVideoEnhancements()
        castMediaHttpServer?.let { bridge ->
            LocalMediaBridgeRegistry.detach(bridge)
            bridge.close()
        }
        castMediaHttpServer = null
        com.malekplay.player.cast.WebCastRegistry.detachServiceFactory(applicationContext)
        if (::networkProfilesPreferences.isInitialized) {
            networkProfilesPreferences.unregisterOnSharedPreferenceChangeListener(profilePreferencesListener)
        }
        cachedWebDavProfiles = null
        unregisterAudioOutputObserver()
        // Audio effects share the application's active audio session. Their lifetime
        // follows the playback service, not the transient player screen ViewModel.
        audioEffectsController.release()
        if (finalSave == null) serviceScope.cancel()
        else finalSave.invokeOnCompletion { serviceScope.cancel() }
        super.onDestroy()
    }


    /**
     * Media3 may classify an in-process MediaController differently across Android
     * versions. The controller package identity is authenticated by the platform,
     * so explicitly allow this app's own controller while keeping external clients
     * behind Media3's trusted-controller policy.
     */
    private fun isTrustedAppController(controller: MediaSession.ControllerInfo): Boolean =
        controller.isTrusted || controller.packageName == packageName

    private val videoEffectSessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            // Keep trusted and external controllers on their respective Media3 command
            // sets. In particular, only this app's trusted controller receives the video
            // surface-routing command required by the Google AI enhancement bridge.
            val trustedAppController = isTrustedAppController(controller)
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().apply {
                if (trustedAppController) {
                    PlaybackVideoEffects.COMMANDS.forEach { add(it) }
                    add(PlaybackSleepTimer.command)
                }
            }.build()
            // Preserve the existing media-control permissions for external controllers,
            // but never let them replace the app's active video output Surface.
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .apply {
                    if (!trustedAppController) remove(Player.COMMAND_SET_VIDEO_SURFACE)
                }
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (!isTrustedAppController(controller)) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            if (customCommand.customAction == PlaybackSleepTimer.ACTION_SET) {
                val minutes = args.getInt(PlaybackSleepTimer.KEY_MINUTES, 0)
                if (minutes !in 0..240) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
                when {
                    args.getBoolean(PlaybackSleepTimer.KEY_END_OF_ITEM, false) -> sleepTimer.setEndOfItem()
                    minutes > 0 -> sleepTimer.setMinutes(minutes)
                    else -> sleepTimer.cancel()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == PlaybackVideoEffects.ACTION_GET_STATE) {
                return Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_SUCCESS, videoEffectStateBundle())
                )
            }
            if (customCommand.customAction == PlaybackVideoEffects.ACTION_OUTPUT_GEOMETRY) {
                val width = args.getInt(PlaybackVideoEffects.KEY_OUTPUT_WIDTH, 0)
                val height = args.getInt(PlaybackVideoEffects.KEY_OUTPUT_HEIGHT, 0)
                val displayWidth = args.getInt(PlaybackVideoEffects.KEY_DISPLAY_WIDTH, 0)
                val displayHeight = args.getInt(PlaybackVideoEffects.KEY_DISPLAY_HEIGHT, 0)
                fun validOrEmpty(w: Int, h: Int) = (w == 0 && h == 0) || EnhancementDisplaySize.validSize(w, h) != null
                if (!validOrEmpty(width, height) || !validOrEmpty(displayWidth, displayHeight)) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
                val before = resolveEnhancementDisplaySize()
                hasPresentationObserver = args.getBoolean(PlaybackVideoEffects.KEY_ENABLED, false)
                enhancementPresentationSize = if (hasPresentationObserver) EnhancementDisplaySize.validSize(width, height) else null
                enhancementOutputDisplaySize = if (hasPresentationObserver) EnhancementDisplaySize.validSize(displayWidth, displayHeight) else null
                if (before != resolveEnhancementDisplaySize() && hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            val requested = args.getBoolean(PlaybackVideoEffects.KEY_ENABLED, false)
            val accepted = when (customCommand.customAction) {
                PlaybackVideoEffects.ACTION_UPSCALING -> setVideoUpscaling(requested)
                PlaybackVideoEffects.ACTION_NOISE_REDUCTION -> setVideoNoiseReduction(requested)
                PlaybackVideoEffects.ACTION_QUALITY_PROFILE -> setVideoEnhancementProfile(
                    VideoEnhancementProfile.fromWireValue(args.getString(PlaybackVideoEffects.KEY_PROFILE))
                )
                PlaybackVideoEffects.ACTION_INTERNAL_GPU_ENHANCEMENT -> setInternalGpuEnhancement(
                    requested,
                    args.getBoolean(PlaybackVideoEffects.KEY_REQUEST_UPSCALING, true),
                    args.getBoolean(PlaybackVideoEffects.KEY_REQUEST_DENOISE, true),
                    args.getBoolean(PlaybackVideoEffects.KEY_REQUEST_VIBRANCE, true)
                )
                PlaybackVideoEffects.ACTION_VIBRANCE -> setVideoVibrance(requested)
                PlaybackVideoEffects.ACTION_COMPARISON_BYPASS -> setVideoComparisonBypass(requested)
                PlaybackVideoEffects.ACTION_CUSTOM_TUNING -> setCustomVideoEnhancement(
                    customMode = args.getBoolean(PlaybackVideoEffects.KEY_CUSTOM_MODE, true),
                    denoiseStrength = args.getFloat(
                        PlaybackVideoEffects.KEY_DENOISE_STRENGTH,
                        customDenoiseStrength
                    ),
                    detailStrength = args.getFloat(
                        PlaybackVideoEffects.KEY_DETAIL_STRENGTH,
                        customDetailStrength
                    ),
                    contrastBoost = args.getFloat(
                        PlaybackVideoEffects.KEY_CONTRAST_BOOST,
                        customContrastBoost
                    ),
                    vibranceStrength = args.getFloat(
                        PlaybackVideoEffects.KEY_VIBRANCE_STRENGTH,
                        customVibranceStrength
                    )
                )
                else -> false
            }
            return Futures.immediateFuture(
                SessionResult(
                    if (accepted) SessionResult.RESULT_SUCCESS
                    else SessionError.ERROR_NOT_SUPPORTED,
                    videoEffectStateBundle()
                )
            )
        }
    }

    private fun videoEffectStateBundle(): Bundle = Bundle().apply {
        putBoolean(PlaybackVideoEffects.KEY_STATE_UPSCALING, videoUpscalingEnabled)
        putBoolean(PlaybackVideoEffects.KEY_STATE_NOISE_REDUCTION, videoNoiseReductionEnabled)
        putBoolean(PlaybackVideoEffects.KEY_STATE_VIBRANCE, videoVibranceEnabled)
        putBoolean(PlaybackVideoEffects.KEY_STATE_AI_BOOST, videoAiBoostEnabled)
        putBoolean(PlaybackVideoEffects.KEY_STATE_BYPASSED, videoEnhancementBypassed)
        putBoolean(PlaybackVideoEffects.KEY_STATE_CUSTOM_MODE, videoCustomTuning)
        putString(PlaybackVideoEffects.KEY_STATE_PROFILE, videoEnhancementProfile.wireValue)
        putString(PlaybackVideoEffects.KEY_STATE_EFFECTIVE_PROFILE, lastEffectiveProfile.wireValue)
        putString(PlaybackVideoEffects.KEY_STATE_DOWNGRADE_REASON, lastDowngradeReason)
        // One-shot GPU recovery report: the counter changes exactly when a
        // recovery happened, so the UI can show the message once.
        putInt(PlaybackVideoEffects.KEY_STATE_GPU_RECOVERY_COUNT, gpuRecoveryCount)
        putString(PlaybackVideoEffects.KEY_STATE_GPU_RECOVERY_MESSAGE, gpuRecoveryMessage)
        putFloat(PlaybackVideoEffects.KEY_STATE_DETAIL_STRENGTH, if (videoCustomTuning) customDetailStrength else lastEffectiveProfile.detailStrength)
        putFloat(PlaybackVideoEffects.KEY_STATE_DENOISE_STRENGTH, if (videoCustomTuning) customDenoiseStrength else lastEffectiveProfile.denoiseStrength)
        putFloat(PlaybackVideoEffects.KEY_STATE_CONTRAST_BOOST, if (videoCustomTuning) customContrastBoost else lastEffectiveProfile.contrastBoost)
        putFloat(PlaybackVideoEffects.KEY_STATE_VIBRANCE_STRENGTH, if (videoCustomTuning) customVibranceStrength else lastEffectiveProfile.vibranceStrength)
        // Read the live registry state; only report the enhancement bridge as
        // attached when enhancement effects are actually installed by the user.
        val registryAttached = localExoPlayer?.let(AssVideoEffectRegistry::isAttached) == true
        videoEffectsBridgeAttached = videoEnhancementPipelineAttached && registryAttached
        val bridgeFailure = localExoPlayer?.let(AssVideoEffectRegistry::lastFailure)
        if (bridgeFailure != null &&
            VideoEnhancementMetrics.snapshot().lastFailure?.contains(bridgeFailure) != true
        ) {
            VideoEnhancementMetrics.recordFailure("ass_overlay_manager", IllegalStateException(bridgeFailure))
        }
        val metrics = VideoEnhancementMetrics.snapshot()
        putBoolean(PlaybackVideoEffects.KEY_DIAG_UPSCALE_SUBMITTED, videoLanczosSubmitted && videoEffectsBridgeAttached)
        putFloat(PlaybackVideoEffects.KEY_DIAG_LOW_RES_BOOST, videoLowResBoost)
        // Publish the exact inputs of the boost decision. Without these, "Lanczos
        // not requested" and a 0% boost could not be told apart from a genuinely
        // native-resolution source, which is how the original defect stayed hidden.
        runCatching {
            val (sourceW, sourceH) = effectiveVideoSize()
            val (displayW, displayH) = resolveEnhancementDisplaySize()
            putInt(PlaybackVideoEffects.KEY_DIAG_SOURCE_WIDTH, sourceW)
            putInt(PlaybackVideoEffects.KEY_DIAG_SOURCE_HEIGHT, sourceH)
            putInt(PlaybackVideoEffects.KEY_DIAG_DISPLAY_WIDTH, displayW)
            putInt(PlaybackVideoEffects.KEY_DIAG_DISPLAY_HEIGHT, displayH)
            putFloat(
                PlaybackVideoEffects.KEY_DIAG_COVERAGE,
                VideoUpscaleTargetPolicy.coverage(sourceW, sourceH, displayW, displayH)
            )
        }
        putString(PlaybackVideoEffects.KEY_DIAG_UPSCALE_REASON, videoLanczosSkipReason)
        putLong(PlaybackVideoEffects.KEY_DIAG_DENOISE_DRAWS, metrics.denoiseDraws)
        putLong(PlaybackVideoEffects.KEY_DIAG_DETAIL_DRAWS, metrics.detailDraws)
        putLong(PlaybackVideoEffects.KEY_DIAG_TOTAL_DRAWS, metrics.processedDraws)
        putString(PlaybackVideoEffects.KEY_DIAG_LAST_EFFECT, metrics.lastEffectName)
        putString(
            PlaybackVideoEffects.KEY_DIAG_LAST_FAILURE,
            // Report a bridge failure only when enhancement was requested or ASS failed.
            bridgeFailure ?: metrics.lastFailure ?: if (hasAnyVideoEnhancementEnabled() && !videoEffectsBridgeAttached) {
                "effects_bridge_not_registered_or_not_operational"
            } else null
        )
        putLong(PlaybackVideoEffects.KEY_DIAG_LAST_PTS_US, metrics.lastPresentationTimeUs)
        putLong(PlaybackVideoEffects.KEY_DIAG_RENDERER_FRAMES, lastRendererFrameCount)
        putLong(PlaybackVideoEffects.KEY_DIAG_AVG_OFFSET_US, lastAverageProcessingOffsetUs)
        putLong(PlaybackVideoEffects.KEY_DIAG_DROPPED_FRAMES, droppedVideoFramesTotal)
        putBoolean(PlaybackVideoEffects.KEY_DIAG_BRIDGE_ATTACHED, videoEffectsBridgeAttached)
        putLong(PlaybackVideoEffects.KEY_DIAG_PROGRAM_CREATIONS, metrics.programCreations)
        putLong(PlaybackVideoEffects.KEY_DIAG_CONFIGURE_CALLS, metrics.configureCalls)
        putLong(PlaybackVideoEffects.KEY_DIAG_DRAW_FRAME_CALLS, metrics.drawFrameCalls)
        putLong(PlaybackVideoEffects.KEY_DIAG_DRAW_FRAME_SUCCESSES, metrics.drawFrameSuccesses)
        putInt(PlaybackVideoEffects.KEY_DIAG_CONFIGURED_WIDTH, metrics.lastConfiguredWidth)
        putInt(PlaybackVideoEffects.KEY_DIAG_CONFIGURED_HEIGHT, metrics.lastConfiguredHeight)
        putString(PlaybackVideoEffects.KEY_DIAG_PIPELINE_STAGE, metrics.lastPipelineStage)
        putLong(PlaybackVideoEffects.KEY_DIAG_RENDERED_FIRST_FRAMES, metrics.renderedFirstFrames)
        putString(PlaybackVideoEffects.KEY_DIAG_LAST_RENDERED_OUTPUT, metrics.lastRenderedOutputType)
        putLong(PlaybackVideoEffects.KEY_DIAG_LAST_RENDER_TIME_MS, metrics.lastRenderedFirstFrameTimeMs)
    }

    private val videoEffectRouteListener = object : Player.Listener {
        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
            if (deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) {
                disableAllVideoEnhancements()
                localExoPlayer?.let {
                    applyEffectChain(
                        it,
                        emptyList(),
                        hasLanczos = false
                    )
                }
            }
        }
    }

    private val enhancementAnalyticsListener = object : AnalyticsListener {
        /**
         * Decoder output size, published the moment the renderer is configured.
         *
         * `player.videoSize` only follows once the first frame reaches the
         * renderer, so the first enhancement pass could run with 0x0 and produce
         * a 0% resolution boost. Frames were then already streaming through the
         * shader with a zero boost, which is why low-resolution clips looked
         * untouched even though thousands of shader draws were counted.
         */
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: androidx.media3.common.Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            publishDecoderState()
            Log.i(
                TAG,
                "video_input_format mime=${format.sampleMimeType ?: "unknown"} " +
                    "size=${format.width}x${format.height} fps=${format.frameRate} " +
                    "bitrate=${format.averageBitrate} " +
                    "colorStandard=${format.colorInfo?.colorSpace} " +
                    "colorTransfer=${format.colorInfo?.colorTransfer} " +
                    "colorRange=${format.colorInfo?.colorRange}"
            )
            if (format.width <= 0 || format.height <= 0) return
            decodedVideoSize = com.malekplay.player.effects.VisibleVideoDimensions.resolve(
                format.width, format.height, format.rotationDegrees, format.pixelWidthHeightRatio
            )
            // Recording the size is not enough: every earlier pass of
            // applyVideoEnhancements() (item transition, play-when-ready, the
            // user's toggle) ran before the decoder published a frame size, so
            // it could only compute a 0x0 source and a 0% boost. Frames then
            // streamed through the shader with that zero boost until some
            // unrelated event happened to re-apply the chain - the exact reason
            // a 144p clip looked untouched while thousands of draws succeeded.
            if (!hasAnyVideoEnhancementEnabled()) return
            runOnPlayerLooper { applyVideoEnhancements() }
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            activeVideoDecoderName = decoderName
            lastVideoDecoderError = null
            videoDecoderGeneration++
            Log.i(TAG, "video_decoder_initialized name=$decoderName initMs=$initializationDurationMs")
            publishDecoderState()
        }

        override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
            // Reject callbacks from an old queue window before comparing decoder
            // names; a stale release for the same codec must not clear the decoder
            // that has already initialized for the current item.
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            if (activeVideoDecoderName == decoderName) {
                activeVideoDecoderName = null
                videoDecoderGeneration++
                Log.i(TAG, "video_decoder_released name=$decoderName")
                publishDecoderState()
            }
        }

        override fun onVideoSizeChanged(
            eventTime: AnalyticsListener.EventTime,
            videoSize: androidx.media3.common.VideoSize
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            // Media3 exposes the rendered output geometry here (dimensions,
            // unapplied rotation and pixel aspect ratio). It does not expose a
            // second complete MediaCodec output Format callback; do not label
            // this geometry as a codec/profile/color-format change.
            Log.i(
                TAG,
                "video_output_geometry_changed size=${videoSize.width}x${videoSize.height} " +
                    "rotation=${videoSize.unappliedRotationDegrees} " +
                    "pixelRatio=${videoSize.pixelWidthHeightRatio}"
            )
            publishDecoderState()
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: androidx.media3.exoplayer.DecoderCounters
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            activeVideoDecoderName = null
            videoDecoderGeneration++
            publishDecoderState()
        }

        override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            Log.w(
                TAG,
                "Video decoder runtime error: ${videoCodecError.javaClass.simpleName}",
                videoCodecError
            )
            lastVideoDecoderError = videoCodecError.javaClass.simpleName
            publishDecoderState()
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            // Media3 confirms a frame reached the configured renderer output.
            // This is a stronger signal than successful shader submission alone.
            VideoEnhancementMetrics.recordRenderedFirstFrame(output, renderTimeMs)
        }

        override fun onVideoFrameProcessingOffset(
            eventTime: AnalyticsListener.EventTime,
            totalProcessingOffsetUs: Long,
            frameCount: Int
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            if (frameCount <= 0) return
            val averageOffsetUs = totalProcessingOffsetUs / frameCount
            lastRendererFrameCount += frameCount.toLong()
            lastAverageProcessingOffsetUs = averageOffsetUs
            val nowMs = android.os.SystemClock.elapsedRealtime()
            // Media3 sends aggregated frame batches. Keep logs bounded even on
            // high frame-rate playback and collect the same baseline when GPU
            // enhancement is disabled.
            if (nowMs - lastVideoProcessingLogAtMs >= VIDEO_DIAGNOSTICS_LOG_INTERVAL_MS) {
                lastVideoProcessingLogAtMs = nowMs
                val gpu = if (hasAnyVideoEnhancementEnabled() || videoEnhancementPipelineAttached) {
                    VideoEnhancementMetrics.snapshot()
                } else null
                Log.d(
                    TAG,
                    "video_frame_sample batch=$frameCount renderedTotal=$lastRendererFrameCount " +
                        "droppedTotal=$droppedVideoFramesTotal avgOffsetUs=$averageOffsetUs " +
                        "gpuDraws=${gpu?.processedDraws ?: 0} " +
                        "gpuEffect=${gpu?.lastEffectName ?: "disabled"}"
                )
            }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            if (!isCurrentVideoAnalyticsEvent(eventTime)) return
            if (droppedFrames <= 0) return
            droppedVideoFramesTotal += droppedFrames.toLong()
            if (!hasAnyVideoEnhancementEnabled()) return
            // Ignore isolated frame drops; react only to a sustained/burst regression.
            if ((droppedFrames >= 3 && elapsedMs <= 1_500L) ||
                (droppedFrames >= 8 && elapsedMs <= 5_000L)
            ) {
                val suggestedCap = if (droppedFrames >= 8) {
                    VideoEnhancementProfile.ECONOMY
                } else {
                    VideoEnhancementProfile.BALANCED
                }
                val currentCap = performanceQualityCap
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (currentCap == null || suggestedCap.ordinal < currentCap.ordinal) {
                    performanceQualityCap = suggestedCap
                    performanceQualityCapSetAtMs = nowMs
                    lastDroppedFrameBurstAtMs = nowMs
                    Log.w(TAG, "Video effects capped after dropped-frame burst: $droppedFrames")
                    // Analytics callbacks are not guaranteed to run on ExoPlayer's
                    // application looper, and applyVideoEnhancements() mutates the
                    // effect graph (AssOverlayManager requires that looper). Post
                    // instead of calling it inline from the playback thread.
                    runOnPlayerLooper {
                        if (hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
                    }
                } else {
                    // Another burst while a cap is already active: the recovery
                    // window is a clean-run timer, so restart it even though the
                    // cap itself does not move. Otherwise a burst at second 19 of
                    // the window would still lift the cap a second later.
                    lastDroppedFrameBurstAtMs = nowMs
                }
                if (performanceQualityCap != null) schedulePerformanceCapRecovery()
            }
        }
    }

    private val localVideoEffectListener = object : Player.Listener {
        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            val next = EnhancementDisplaySize.validSize(width, height)
            if (next == enhancementSurfaceSize) return
            enhancementSurfaceSize = next
            lastResolvedLanczosTarget = null
            if (hasAnyVideoEnhancementEnabled()) {
                runOnPlayerLooper { applyVideoEnhancements() }
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            decoderRecoveryRetriedMediaId = null
            activeVideoDecoderName = null
            lastVideoDecoderError = null
            videoDecoderGeneration++
            publishDecoderState()
            performanceQualityCap = null
            performanceQualityCapSetAtMs = 0L
            lastDroppedFrameBurstAtMs = 0L
            performanceCapRecoveryJob?.cancel()
            performanceCapRecoveryJob = null
            lastObservedVideoTrackSignature = null
            // A new item gets its own single GPU-recovery attempt.
            gpuRecoveryRetriedMediaId = null
            gpuRecoveryMessage = null
            VideoEnhancementMetrics.resetPlaybackSession()
            lastRendererFrameCount = 0L
            lastAverageProcessingOffsetUs = 0L
            droppedVideoFramesTotal = 0L
            lastVideoProcessingLogAtMs = 0L
            decodedVideoSize = null
            // The hold-to-compare bypass is a momentary gesture, so it must never
            // survive into a new item. A cancelled gesture used to leave it
            // latched, and the viewer then watched the untouched picture while
            // the panel still reported enhancement as active.
            clearStaleComparisonBypass()
            // The shader chain itself must be rebuilt for the new item because the
            // Lanczos target depends on the new frame size, but the *requested*
            // settings are re-applied instead of being switched off.
            //
            // Reported on device: the toggle in the panel stayed on after a queue
            // transition while the diagnostics reported enhancement stopped, the
            // bridge attached, Lanczos "not requested" and a 0% boost - the viewer
            // had asked for enhancement, the service had silently revoked it, and
            // the UI kept showing the request as satisfied. Re-applying keeps the
            // switch and the pipeline in agreement: the new item is enhanced too,
            // and if the pipeline genuinely cannot run the switch turns off through
            // the normal rejection path in applyVideoEnhancements().
            val wasPipelineAttached = videoEnhancementPipelineAttached
            val requestedEffectsKept = hasAnyVideoEnhancementEnabled()
            // Reset the per-item derived state without clearing the user's request.
            videoLanczosSkipReason = null
            lastResolvedLanczosTarget = null
            lastAppliedEnhancementSignature = null
            if (wasPipelineAttached && !requestedEffectsKept) {
                applyEffectChain(
                    localExoPlayer ?: return,
                    emptyList(),
                    hasLanczos = false,
                    allowRebind = false
                )
            }
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            // Media3 can publish an empty/initial track snapshot before selection.
            // Keep requested effects pending until the video track is actually known.
            val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            // Audio-only/initial snapshots can arrive before the video group is published.
            // Do not discard a pending user request until Media3 reports video tracks.
            if (videoGroups.isEmpty()) return
            val hasSelectedVideo = videoGroups.any { it.isSelected }
            if (!hasSelectedVideo) return
            val player = localExoPlayer ?: return
            val (trackWidth, trackHeight) = effectiveVideoSize()
            val requestSignature = listOf(
                trackWidth,
                trackHeight,
                videoGroups.joinToString(",") { "${it.isSelected}:${it.length}" },
                videoUpscalingEnabled,
                videoNoiseReductionEnabled,
                videoVibranceEnabled,
                videoAiBoostEnabled,
                videoCustomTuning,
                videoEnhancementProfile.wireValue,
                performanceQualityCap?.wireValue.orEmpty()
            ).joinToString("|")
            if (requestSignature == lastObservedVideoTrackSignature) return
            lastObservedVideoTrackSignature = requestSignature
            if (hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY && hasAnyVideoEnhancementEnabled()) {
                applyVideoEnhancements()
            }
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            lastObservedVideoTrackSignature = null
            if (hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
        }
    }

    /**
     * Analytics callbacks can arrive after a playlist transition or decoder teardown.
     * Accept telemetry only when the callback's window UID still identifies the
     * player's current window. Comparing media IDs alone is insufficient because
     * the same media item may appear more than once in a queue.
     */
    private fun isCurrentVideoAnalyticsEvent(eventTime: AnalyticsListener.EventTime): Boolean {
        val player = localExoPlayer ?: return false
        val eventTimeline = eventTime.timeline
        val currentTimeline = player.currentTimeline
        val eventWindowIndex = eventTime.windowIndex
        val currentWindowIndex = player.currentMediaItemIndex
        if (eventTimeline.isEmpty || currentTimeline.isEmpty ||
            eventWindowIndex !in 0 until eventTimeline.windowCount ||
            currentWindowIndex !in 0 until currentTimeline.windowCount
        ) {
            return false
        }
        val eventWindow = eventTimeline.getWindow(
            eventWindowIndex,
            androidx.media3.common.Timeline.Window()
        )
        val currentWindow = currentTimeline.getWindow(
            currentWindowIndex,
            androidx.media3.common.Timeline.Window()
        )
        return VideoAnalyticsWindowPolicy.belongsToCurrentWindow(
            eventWindow.uid,
            currentWindow.uid
        )
    }

    private fun publishDecoderState() {
        val session = mediaSession ?: return
        val name = activeVideoDecoderName
        session.setSessionExtras(Bundle(session.sessionExtras).apply {
            putString(DecoderInfo.KEY_VIDEO_DECODER_NAME, name)
            putString(DecoderInfo.KEY_VIDEO_DECODER_ACCELERATION, DecoderInfo.accelerationForDecoderName(name).name)
            putLong(DecoderInfo.KEY_VIDEO_DECODER_GENERATION, videoDecoderGeneration)
            putString(DecoderInfo.KEY_VIDEO_DECODER_ERROR, lastVideoDecoderError)
        })
    }

    /** One position preserving retry for a fatal codec failure after Media3 fallback. */
    private fun scheduleDecoderFailureRecovery() {
        val player = localExoPlayer ?: return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (decoderRecoveryRetriedMediaId == mediaId) return
        decoderRecoveryRetriedMediaId = mediaId
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        val playbackParameters = player.playbackParameters
        val playWhenReady = player.playWhenReady
        activeVideoDecoderName = null
        videoDecoderGeneration++
        publishDecoderState()
        player.seekTo(positionMs)
        player.prepare()
        player.playbackParameters = playbackParameters
        player.playWhenReady = playWhenReady
        Log.i(TAG, "Retrying fatal video decoder failure once for current media item")
    }

    /**
     * The frame size to base enhancement decisions on.
     *
     * Prefers the player's published video size and falls back to the decoder
     * format, because the first enhancement pass can legitimately run before
     * Media3 reports a frame size. Returning 0x0 is still possible and remains
     * handled by the callers, but it now only happens before the decoder has
     * announced its output format at all.
     */
    private fun effectiveVideoSize(): Pair<Int, Int> {
        val published = localExoPlayer?.videoSize
        if (published != null) {
            com.malekplay.player.effects.VisibleVideoDimensions.resolve(
                published.width, published.height, published.unappliedRotationDegrees, published.pixelWidthHeightRatio
            )?.let { return it }
        }
        return decodedVideoSize ?: (0 to 0)
    }

    /** Effects are explicit, per-video opt-ins and only run on local clear video playback. */
    private fun isLocalClearVideoSession(): Boolean {
        val player = localExoPlayer ?: return false
        val sessionPlayer = mediaSession?.player ?: return false
        return sessionPlayer.deviceInfo.playbackType != DeviceInfo.PLAYBACK_TYPE_REMOTE &&
            player.currentMediaItem?.localConfiguration?.drmConfiguration == null
    }

    private fun canApplyLocalVideoEnhancement(): Boolean {
        val player = localExoPlayer ?: return false
        val (width, height) = effectiveVideoSize()
        return isLocalClearVideoSession() &&
            player.currentTracks.groups.any { it.isSelected && it.type == C.TRACK_TYPE_VIDEO } &&
            width > 0 && height > 0
    }

    private fun setVideoUpscaling(enabled: Boolean): Boolean {
        if (enabled && !isLocalClearVideoSession()) return false
        if (enabled) clearStaleComparisonBypass()
        val previous = videoUpscalingEnabled
        if (enabled && !hasAnyVideoEnhancementEnabled()) VideoEnhancementMetrics.resetPlaybackSession()
        videoUpscalingEnabled = enabled
        if (applyVideoEnhancements()) return true
        videoUpscalingEnabled = previous
        applyVideoEnhancements()
        return false
    }

    private fun setVideoNoiseReduction(enabled: Boolean): Boolean {
        if (enabled && !isLocalClearVideoSession()) return false
        if (enabled) clearStaleComparisonBypass()
        val previous = videoNoiseReductionEnabled
        if (enabled && !hasAnyVideoEnhancementEnabled()) VideoEnhancementMetrics.resetPlaybackSession()
        videoNoiseReductionEnabled = enabled
        if (applyVideoEnhancements()) return true
        videoNoiseReductionEnabled = previous
        applyVideoEnhancements()
        return false
    }

    private fun setVideoVibrance(enabled: Boolean): Boolean {
        if (enabled && !isLocalClearVideoSession()) return false
        if (enabled) clearStaleComparisonBypass()
        val previous = videoVibranceEnabled
        if (enabled && !hasAnyVideoEnhancementEnabled()) VideoEnhancementMetrics.resetPlaybackSession()
        videoVibranceEnabled = enabled
        if (applyVideoEnhancements()) return true
        videoVibranceEnabled = previous
        applyVideoEnhancements()
        return false
    }

    /**
     * Drops a latched hold-to-compare bypass.
     *
     * The bypass is only supposed to live for as long as a finger holds the
     * comparison surface, but a gesture that ends without a release (the sheet
     * is scrollable, so a drag cancels it) leaves the service rendering the
     * original picture. Nothing else re-sends `false` in that case, so every
     * path that deliberately re-establishes enhancement clears it defensively.
     */
    private fun clearStaleComparisonBypass() {
        if (videoEnhancementBypassed) {
            videoEnhancementBypassed = false
            Log.i(TAG, "Cleared stale hold-to-compare bypass before enabling enhancement")
        }
    }

    /**
     * Steps the dropped-frame ceiling back up after a clean recovery window.
     *
     * Without this the cap was permanent for the whole item: one burst of
     * dropped frames silently pinned playback to ECONOMY even after the device
     * cooled down or the one-off hiccup passed, and only skipping to the next
     * video restored the user's preset. Any new burst cancels the pending
     * recovery and pushes the deadline out again.
     */
    private fun schedulePerformanceCapRecovery() {
        performanceCapRecoveryJob?.cancel()
        performanceCapRecoveryJob = null
        if (performanceQualityCap == null) return
        performanceCapRecoveryJob = serviceScope.launch {
            delay(VideoEnhancementCapRecoveryPolicy.RECOVERY_WINDOW_MS)
            val currentCap = performanceQualityCap ?: return@launch
            if (!hasAnyVideoEnhancementEnabled()) return@launch
            // Re-check instead of trusting the delay alone: a new burst that
            // arrived while this job slept must win, and the burst handler is
            // not guaranteed to have cancelled us on the same looper turn.
            val lastBurstAt = lastDroppedFrameBurstAtMs
            if (lastBurstAt != 0L && !VideoEnhancementCapRecoveryPolicy.isDue(
                    android.os.SystemClock.elapsedRealtime() - lastBurstAt
                )
            ) {
                schedulePerformanceCapRecovery()
                return@launch
            }
            val nextCap = VideoEnhancementCapRecoveryPolicy.recover(currentCap)
            performanceQualityCap = nextCap
            performanceQualityCapSetAtMs = android.os.SystemClock.elapsedRealtime()
            Log.i(TAG, "Video effects cap recovered: $currentCap -> ${nextCap ?: "none"}")
            runOnPlayerLooper {
                if (hasAnyVideoEnhancementEnabled()) applyVideoEnhancements()
            }
            if (nextCap != null) serviceScope.launch { schedulePerformanceCapRecovery() }
        }
    }

    private fun setVideoComparisonBypass(bypassed: Boolean): Boolean {
        videoEnhancementBypassed = bypassed
        return applyVideoEnhancements()
    }

    private fun setVideoEnhancementProfile(profile: VideoEnhancementProfile): Boolean {
        val previousProfile = videoEnhancementProfile
        val previousUpscaling = videoUpscalingEnabled
        val previousCustom = videoCustomTuning
        videoEnhancementProfile = profile
        videoCustomTuning = false
        // Selecting a preset only changes the saved tuning. The master switch is
        // the sole control that activates GPU processing, so browsing presets while
        // enhancement is OFF must never attach a video-effect chain.
        if (!hasAnyVideoEnhancementEnabled()) {
            applyVideoEnhancements()
            return true
        }
        if (applyVideoEnhancements()) return true
        videoEnhancementProfile = previousProfile
        videoUpscalingEnabled = previousUpscaling
        videoCustomTuning = previousCustom
        applyVideoEnhancements()
        return false
    }

    private fun setCustomVideoEnhancement(
        customMode: Boolean,
        denoiseStrength: Float,
        detailStrength: Float,
        contrastBoost: Float,
        vibranceStrength: Float
    ): Boolean {
        if (!isLocalClearVideoSession()) return false
        val prevCustom = videoCustomTuning
        val prevDenoise = customDenoiseStrength
        val prevDetail = customDetailStrength
        val prevContrast = customContrastBoost
        val prevVibrance = customVibranceStrength
        videoCustomTuning = customMode
        customDenoiseStrength = denoiseStrength.coerceIn(0f, 0.60f)
        customDetailStrength = detailStrength.coerceIn(0f, 1.20f)
        customContrastBoost = contrastBoost.coerceIn(0f, 0.22f)
        customVibranceStrength = vibranceStrength.coerceIn(0f, 0.35f)
        // Fine-tuning values are preferences, not an activation command. Keep
        // every processing stage OFF until the user enables the master switch.
        if (!hasAnyVideoEnhancementEnabled()) {
            applyVideoEnhancements()
            return true
        }
        if (applyVideoEnhancements()) return true
        videoCustomTuning = prevCustom
        customDenoiseStrength = prevDenoise
        customDetailStrength = prevDetail
        customContrastBoost = prevContrast
        customVibranceStrength = prevVibrance
        applyVideoEnhancements()
        return false
    }

    /** Switch both internal GPU stages (plus AI boost & vibrance) in one service transaction. */
    private fun setInternalGpuEnhancement(
        enabled: Boolean, upscale: Boolean = true, denoise: Boolean = true, vibrance: Boolean = true
    ): Boolean {
        if (enabled && !isLocalClearVideoSession()) return false
        if (enabled) clearStaleComparisonBypass()
        val previousUpscaling = videoUpscalingEnabled
        val previousDenoise = videoNoiseReductionEnabled
        val previousVibrance = videoVibranceEnabled
        val previousAiBoost = videoAiBoostEnabled
        if (enabled && !hasAnyVideoEnhancementEnabled()) VideoEnhancementMetrics.resetPlaybackSession()
        videoUpscalingEnabled = enabled && upscale
        videoNoiseReductionEnabled = enabled && denoise
        videoVibranceEnabled = enabled && vibrance
        videoAiBoostEnabled = enabled
        if (applyVideoEnhancements()) return true
        videoUpscalingEnabled = previousUpscaling
        videoNoiseReductionEnabled = previousDenoise
        videoVibranceEnabled = previousVibrance
        videoAiBoostEnabled = previousAiBoost
        applyVideoEnhancements()
        return false
    }


    /**
     * Pixel size of the surface the video frame is actually presented on.
     *
     * Media3 reports the actual output surface, including embedded and rotated
     * playback. Until it exists, use display-based metrics without a window token.
     */
    private fun resolveEnhancementDisplaySize(): Pair<Int, Int> {
        // Google routes the decoder to an input Surface. Its dimensions are not
        // the visible output; the UI observer remains authoritative during routing.
        val preferred = EnhancementDisplaySize.resolve(
            enhancementPresentationSize,
            if (hasPresentationObserver) null else enhancementSurfaceSize,
            enhancementOutputDisplaySize, null
        )
        if (preferred.first > 0) return preferred
        runCatching {
            // A Service has no window token. DisplayManager works on API 23+;
            // this is only the initial fallback before Media3 reports its surface.
            val display = getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Modes contain the physical resolution; the legacy getRealSize call
                // is deprecated and can report the compat-scaled size instead.
                display.mode?.takeIf { it.physicalWidth > 0 && it.physicalHeight > 0 }?.let {
                    EnhancementDisplaySize.validSize(it.physicalWidth, it.physicalHeight)
                        ?.let { size -> return size }
                }
            }
            val size = android.graphics.Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            EnhancementDisplaySize.validSize(size.x, size.y)?.let { return it }
        }
        @Suppress("DEPRECATION")
        val metrics = resources.displayMetrics
        return EnhancementDisplaySize.validSize(metrics.widthPixels, metrics.heightPixels) ?: (0 to 0)
    }

    private fun resolveVideoEnhancementTuning() = run {
        val activityManager = getSystemService(ActivityManager::class.java)
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                getSystemService(PowerManager::class.java)?.currentThermalStatus
            }.getOrNull()
        } else null
        VideoEnhancementPolicy.resolve(
            requested = videoEnhancementProfile,
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = activityManager?.isLowRamDevice == true,
            memoryClassMb = activityManager?.memoryClass ?: 256,
            thermalStatus = thermalStatus,
            performanceCap = performanceQualityCap
        )
    }

    /** Runs [block] on ExoPlayer's application looper, inline when already there. */
    private fun runOnPlayerLooper(block: () -> Unit) {
        val player = localExoPlayer
        val looper = player?.applicationLooper
        if (looper == null) {
            block()
            return
        }
        if (Looper.myLooper() == looper) block() else playerLooperHandler(looper).post(Runnable { block() })
    }

    /**
     * One Handler per player looper instead of a new allocation per call: this is
     * used from error and thermal listeners that can fire in bursts.
     */
    private fun playerLooperHandler(looper: Looper): Handler =
        synchronized(playerLooperHandlers) {
            playerLooperHandlers.getOrPut(looper) { Handler(looper) }
        }

    private fun hasAnyVideoEnhancementEnabled(): Boolean =
        videoUpscalingEnabled || videoNoiseReductionEnabled || videoVibranceEnabled

    private fun disableAllVideoEnhancements() {
        videoUpscalingEnabled = false
        videoNoiseReductionEnabled = false
        videoVibranceEnabled = false
        videoAiBoostEnabled = false
        videoEnhancementBypassed = false
        lastResolvedLanczosTarget = null
        videoLanczosSkipReason = null
        lastAppliedEnhancementSignature = null
        lastDowngradeReason = null
        videoDenoisePipeline?.update(VideoEnhancementPipelineConfig())
        videoEnhancementPipeline?.update(VideoEnhancementPipelineConfig())
        videoEffectsBridgeAttached = false
        videoLanczosSubmitted = false
    }

    private fun applyVideoEnhancements(): Boolean {
        val player = localExoPlayer ?: return false
        if (!hasAnyVideoEnhancementEnabled()) {
            videoLanczosSubmitted = false
            videoAiBoostEnabled = false
            videoEnhancementBypassed = false
            lastDowngradeReason = null
            videoDenoisePipeline?.update(VideoEnhancementPipelineConfig())
            videoEnhancementPipeline?.update(VideoEnhancementPipelineConfig())
            val detached = applyEffectChain(
                player,
                emptyList(),
                hasLanczos = false,
                lanczosTarget = null
            )
            videoEffectsBridgeAttached = false
            lastAppliedEnhancementSignature = if (detached) "disabled" else null
            return detached
        }
        if (!isLocalClearVideoSession()) {
            disableAllVideoEnhancements()
            applyEffectChain(
                player,
                emptyList(),
                hasLanczos = false
            )
            videoEffectsBridgeAttached = false
            return false
        }
        // Resolve and publish the requested shader configuration before checking
        // track readiness. The first decoded frame can race the track/size callbacks;
        // it must never enter an attached-but-still-pass-through pipeline after the
        // user has already enabled denoise/detail enhancement.
        val tuning = resolveVideoEnhancementTuning()
        val profile = tuning.effective
        lastEffectiveProfile = profile
        lastDowngradeReason = tuning.downgradeReason
        if (tuning.downgradeReason != null) {
            Log.w(TAG, "Video enhancement profile capped: ${tuning.downgradeReason}")
        }
        // An enlargement factor the user can actually see: how many physical
        // display pixels each decoded sample has to cover. Highly magnified,
        // compressed sources are exactly the case where a fixed-strength
        // unsharp mask is invisible, so the shader scales its macro-contrast
        // work with this value instead of only relying on preset strengths.
        val (sourceWidth, sourceHeight) = effectiveVideoSize()
        val displayCfg = resolveEnhancementDisplaySize()
        val format = player.videoFormat
        // Match the perceptual edge masks to the primaries declared by the selected format.
        // Unknown and BT.709 sources keep the BT.709 coefficients; HDR transfer alone
        // is not used to guess a BT.2020 colour space.
        val useBt2020Luma = format?.colorInfo?.colorSpace == C.COLOR_SPACE_BT2020
        val adaptive = VideoEnhancementPolicy.adapt(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            displayWidth = displayCfg.first,
            displayHeight = displayCfg.second,
            tuning = tuning,
            bitrate = format?.averageBitrate ?: -1,
            frameRate = format?.frameRate ?: -1f
        )
        val lowResBoost = adaptive.resolutionBoost
        videoLowResBoost = lowResBoost
        // Magnification describes display geometry, independently of source quality.
        val magnification = adaptive.magnification
        // Texels of the detail stage's input that cover one source pixel: 1.0
        // when the shader receives decoded pixels, larger once Lanczos sits in
        // front of it. The detail taps use this so the reconstructed band stays
        // at the source-pixel scale instead of inside one interpolated pixel.
        val resolvedLanczosTarget = if (videoUpscalingEnabled && canApplyLocalVideoEnhancement()) {
            adaptive.upscaleTarget
        } else null
        val detailTexelScale = VideoUpscaleTargetPolicy.detailTexelScale(
            sourceWidth, sourceHeight, resolvedLanczosTarget
        )
        // Resolution/compression scaling also applies to custom settings, within
        // their user-selected ceilings. High-resolution sources receive light work.
        val activeDenoiseStrength = (if (videoCustomTuning) {
            customDenoiseStrength
        } else profile.denoiseStrength) * adaptive.denoiseScale
        val activeDetailStrength = (if (videoCustomTuning) {
            customDetailStrength
        } else VideoEnhancementPolicy.detailStrengthFor(profile.detailStrength, lowResBoost)) * adaptive.detailScale
        val activeContrastBoost = (if (videoCustomTuning) {
            customContrastBoost
        } else VideoEnhancementPolicy.contrastBoostFor(profile.contrastBoost, lowResBoost)) * adaptive.detailScale
        val activeClarityStrength = (if (videoCustomTuning) {
            (customDetailStrength * 0.21f).coerceIn(0f, 0.30f)
        } else VideoEnhancementPolicy.clarityStrengthFor(profile.clarityStrength, lowResBoost)) * adaptive.detailScale
        val activeVibranceStrength = when {
            !videoVibranceEnabled -> 0f
            videoCustomTuning -> customVibranceStrength
            else -> VideoEnhancementPolicy.vibranceStrengthFor(
                profile.vibranceStrength,
                lowResBoost
            )
        }
        // Denoise consumes original decoded pixels. The second stage receives
        // the optional upscaled texture and performs detail/contrast/vibrance work.
        videoDenoisePipeline?.update(
            VideoEnhancementPipelineConfig(
                denoiseEnabled = videoNoiseReductionEnabled && activeDenoiseStrength > 0.01f,
                detailEnabled = false,
                aiBoostEnabled = videoAiBoostEnabled && videoNoiseReductionEnabled && activeDenoiseStrength > 0.01f,
                denoiseStrength = activeDenoiseStrength,
                compressionPressure = adaptive.compressionPressure,
                resolutionBoost = lowResBoost,
                bt2020ColorSpace = useBt2020Luma,
                bypassed = videoEnhancementBypassed
            )
        )
        // The detail/contrast/clarity stage follows any video-quality stage the
        // user switched on. Previously it required upscaling as well, so a
        // denoise-only session (or one where Lanczos was skipped because the
        // source already filled the display) drew denoise frames whose detail
        // pass was a no-op - the exact "enhancement runs but nothing changes"
        // report. Vibrance-only stays a pure colour change.
        // The detail stage only earns its 8-tap spatial pass when it actually
        // has spatial work to do. Custom Vibrance-only used to satisfy the
        // condition through videoCustomTuning and then executed the full
        // spatial shader with zero strengths; a vibrance-only configuration
        // now takes the shader's single-fetch colour path instead.
        val hasSpatialStrengths = activeDetailStrength > 0.01f ||
            activeContrastBoost > 0.01f ||
            activeClarityStrength > 0.01f
        val detailStageActive = (videoUpscalingEnabled ||
            videoNoiseReductionEnabled ||
            videoCustomTuning) && adaptive.detailScale > 0.04f && hasSpatialStrengths
        videoEnhancementPipeline?.update(
            VideoEnhancementPipelineConfig(
                denoiseEnabled = false,
                detailEnabled = detailStageActive,
                aiBoostEnabled = videoAiBoostEnabled && detailStageActive,
                detailStrength = activeDetailStrength,
                contrastBoost = activeContrastBoost,
                clarityStrength = activeClarityStrength,
                vibranceStrength = activeVibranceStrength,
                resolutionBoost = lowResBoost,
                sourceTexelScale = detailTexelScale,
                bt2020ColorSpace = useBt2020Luma,
                bypassed = videoEnhancementBypassed
            )
        )

        // A user may toggle an effect while Media3 is still selecting tracks or
        // reporting the first frame size. Accept it as pending; listeners above
        // will apply the size-dependent Lanczos stage when the selected format is known.
        if (!canApplyLocalVideoEnhancement()) {
            // A request may be accepted before Media3 selects a video track, but it
            // must never be reported as successful unless the always-on GPU stage is
            // actually installed in the service-owned player's effect graph.
            val denoisePipeline = videoDenoisePipeline
            val detailPipeline = videoEnhancementPipeline
            if (denoisePipeline == null || detailPipeline == null) {
                VideoEnhancementMetrics.recordFailure(
                    "pending_effect_graph_attach",
                    IllegalStateException("GPU enhancement pipelines were not created")
                )
                return false
            }
            val pipelineReady = VideoEnhancementPolicy.canAcceptPendingEnhancementRequest(
                pipelineCreated = true,
                pipelineAttached = videoEnhancementPipelineAttached,
                registryOperational = AssVideoEffectRegistry.isAttached(player)
            )
            val attached = pipelineReady || applyEffectChain(
                player,
                listOf(denoisePipeline, detailPipeline),
                hasLanczos = false
            )
            videoEffectsBridgeAttached = attached
            if (!attached) {
                val reason = AssVideoEffectRegistry.lastFailure(player)
                    ?: "GPU enhancement pipeline is not attached while video track selection is pending"
                VideoEnhancementMetrics.recordFailure(
                    "pending_effect_graph_attach",
                    IllegalStateException(reason)
                )
                Log.e(TAG, "Cannot accept pending video enhancement request: $reason")
                return false
            }
            // The request is now safely queued in an operational graph. Track and
            // frame readiness are separate and will be re-evaluated by player listeners.
            return true
        }

        val effects = ArrayList<Effect>(4)
        var lanczosEffect: Effect? = null
        var lanczosTarget: VideoUpscaleTarget? = null
        videoLanczosSubmitted = false
        videoLanczosSkipReason = null
        if (videoUpscalingEnabled) {
            val (videoWidth, videoHeight) = effectiveVideoSize()
            val display = resolveEnhancementDisplaySize()
            // Keep older GPUs within a predictable texture budget rather than
            // allocating a native-resolution intermediate surface unconditionally.
            // Use the same target for resampling and the detail shader's input texels.
            val target = resolvedLanczosTarget
            if (target != null) lastResolvedLanczosTarget = target
            lanczosTarget = target
            if (target != null) {
                lanczosEffect = LanczosResample.scaleToFitWithFlexibleOrientation(
                    target.longEdge,
                    target.shortEdge
                )
                videoLanczosSubmitted = true
                Log.i(TAG, "Lanczos upscale target=" + target.longEdge + "x" + target.shortEdge +
                    "; source=" + videoWidth + "x" + videoHeight +
                    "; display=" + display.first + "x" + display.second +
                    "; coverage=" + VideoUpscaleTargetPolicy.coverage(
                        videoWidth, videoHeight, display.first, display.second
                    ))
            } else {
                videoLanczosSkipReason = if (videoWidth <= 0 || videoHeight <= 0) {
                    "unknown_source_size"
                } else {
                    "source_already_fills_display"
                }
                Log.i(TAG, "Lanczos upscale skipped: " + videoLanczosSkipReason +
                    "; source=" + videoWidth + "x" + videoHeight +
                    "; display=" + display.first + "x" + display.second +
                    "; coverage=" + VideoUpscaleTargetPolicy.coverage(
                        videoWidth, videoHeight, display.first, display.second
                    ))
            }
        }
        // Enforce source-space denoise -> optional resampling -> output-space detail.
        // Omit inactive passes entirely, including high-resolution and thermal bypasses.
        VideoEnhancementPolicy.processingOrder(includeUpscale = lanczosEffect != null).forEach { stage ->
            when (stage) {
                // hasAttachedStage ignores the hold-to-compare bypass on purpose:
                // bypass zeroes the shader uniforms instead of removing the stage
                // from the graph, so the effect list (and Lanczos) never changes
                // while the compare button is held.
                VideoEnhancementStage.DENOISE -> videoDenoisePipeline?.takeIf { it.currentConfig().hasAttachedStage }?.let(effects::add)
                VideoEnhancementStage.UPSCALE -> lanczosEffect?.let(effects::add)
                VideoEnhancementStage.DETAIL -> videoEnhancementPipeline?.takeIf { it.currentConfig().hasAttachedStage }?.let(effects::add)
            }
        }
        val (appliedWidth, appliedHeight) = effectiveVideoSize()
        // The hold-to-compare bypass is a shader uniform, not a graph change.
        // It must never appear in this signature: previously every press and
        // release changed hasActiveStage, forced setVideoEffects() with a
        // different effect list (rebuilding LanczosResample) and, when
        // upscaling was off, dropped the list to emptyList() - a full
        // stop()/seekTo()/prepare() rebind for a momentary gesture.
        val signature = listOf(
            appliedWidth,
            appliedHeight,
            videoUpscalingEnabled,
            videoNoiseReductionEnabled,
            videoVibranceEnabled,
            videoAiBoostEnabled,
            videoCustomTuning,
            videoDenoisePipeline?.currentConfig()?.hasAttachedStage,
            videoEnhancementPipeline?.currentConfig()?.hasAttachedStage,
            (magnification * 1000f).toInt(),
            profile.wireValue,
            tuning.downgradeReason.orEmpty(),
            lanczosTarget?.longEdge ?: 0,
            lanczosTarget?.shortEdge ?: 0
        ).joinToString("|")
        if (signature == lastAppliedEnhancementSignature &&
            videoEffectsBridgeAttached && AssVideoEffectRegistry.isAttached(player)
        ) {
            return true
        }
        val applied = runCatching {
            applyEffectChain(
                player,
                effects,
                hasLanczos = videoLanczosSubmitted,
                lanczosTarget = lanczosTarget
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to apply local video enhancement effects", error)
        }.getOrDefault(false)
        videoEffectsBridgeAttached = applied
        if (!applied) {
            // AssOverlayManager preserves its last known-good effect list when a replacement
            // is rejected. Clear that list explicitly after disabling the request so a stale
            // GPU chain cannot keep running while the UI reports that enhancement is off.
            val rejectionReason = AssVideoEffectRegistry.lastFailure(player)
                ?: "AssVideoEffectRegistry rejected the effect list (manager missing, non-operational, or wrong player looper)"
            VideoEnhancementMetrics.recordFailure(
                "effect_apply",
                IllegalStateException(rejectionReason)
            )
            Log.e(TAG, "Video enhancement chain was rejected: $rejectionReason")
            disableAllVideoEnhancements()
            val cleared = runCatching {
                applyEffectChain(
                    player,
                    emptyList(),
                    hasLanczos = false
                )
            }.getOrDefault(false)
            videoEffectsBridgeAttached = false
            if (!cleared) {
                Log.e(TAG, "Could not clear the previous video enhancement chain after rejection")
            }
            return false
        }
        lastAppliedEnhancementSignature = signature
        Log.i(
            TAG,
            "Video effects applied: " + effects.joinToString { it.javaClass.simpleName } +
                "; source=" + appliedWidth + "x" + appliedHeight +
                "; profile=" + profile.wireValue +
                "; api=" + Build.VERSION.SDK_INT +
                "; downgrade=" + (tuning.downgradeReason ?: "none")
        )
        return true
    }

    /**
     * Schedules the one-shot GPU recovery after an effect-pipeline failure.
     *
     * Runs outside the listener callback because it stops/prepares the player,
     * and re-entering ExoPlayer from inside its own error dispatch is unsafe.
     */
    private fun scheduleGpuFailureRecovery(errorCode: Int) {
        val player = localExoPlayer ?: return
        val mediaId = player.currentMediaItem?.mediaId
        if (mediaId == null) {
            // Nothing to resume; the ordinary error banner explains the failure.
            return
        }
        val alreadyRetried = gpuRecoveryRetriedMediaId == mediaId
        // The GPU chain is only a suspect while it is actually installed. A plain
        // hardware-path decoding failure must not be "recovered" by tearing down
        // effects that were never attached.
        val gpuPipelineActive = videoEnhancementPipelineAttached || videoEffectsBridgeAttached
        if (!GpuFailureRecoveryPolicy.shouldAttemptRecovery(
                errorCode = errorCode,
                gpuPipelineWasActive = gpuPipelineActive,
                alreadyRetriedForThisItem = alreadyRetried
            )
        ) {
            // Retrying here would loop prepare/fail forever. If effects were
            // active and this item already burned its retry, say so once; when no
            // GPU chain was attached the failure is unrelated to enhancement and
            // the normal playback error is the honest message.
            if (gpuPipelineActive) publishGpuRecoveryMessage(GpuFailureRecoveryPolicy.userMessageRes(false))
            else Log.i(TAG, "Playback error is not a GPU-pipeline failure; leaving it to the UI")
            return
        }
        gpuRecoveryRetriedMediaId = mediaId
        // ExoPlayer is created on the service's main looper in onCreate().
        check(player.applicationLooper == Looper.getMainLooper())
        gpuRecovery.replace { recoverFromGpuFailure(mediaId) }
    }

    /**
     * Publishes a localised recovery explanation and bumps the one-shot counter.
     *
     * The counter is what the UI watches: it re-reads the effect-state bundle on
     * every READY transition and on each diagnostics poll, so the explanation is
     * delivered even though a MediaSession cannot push a bundle on its own.
     */
    private fun publishGpuRecoveryMessage(@StringRes messageRes: Int) {
        gpuRecoveryMessage = runCatching { getString(messageRes) }.getOrNull()
        gpuRecoveryCount += 1
    }

    /**
     * Drops the shader chain, returns to the plain hardware surface and resumes.
     *
     * Every step is defensive: an exception here would turn a recoverable effect
     * failure into a crash, which is worse than the original bug.
     */
    private fun recoverFromGpuFailure(mediaId: String) {
        val player = localExoPlayer ?: return
        if (player.currentMediaItem?.mediaId != mediaId) return
        val positionMs = GpuFailureRecoveryPolicy.recoveryPositionMs(
            positionMs = player.currentPosition,
            durationMs = player.duration
        )
        val resumePlaying = player.playWhenReady
        // Detach the optional GPU chain first: Media3 keeps the failing effect
        // list in its renderer, so re-preparing without this repeats the failure.
        disableAllVideoEnhancements()
        val detached = runCatching {
            applyEffectChain(
                player,
                emptyList(),
                hasLanczos = false,
                allowRebind = false
            )
        }.onFailure { error -> Log.e(TAG, "Could not detach GPU effects during recovery", error) }
            .getOrDefault(false)
        if (!detached) {
            Log.w(TAG, "GPU effects could not be detached cleanly; continuing with a plain resume")
        }
        videoEffectsBridgeAttached = false
        // Save the position *before* prepare(): a failed prepare must not leave the
        // progress table pointing at the start of the item.
        val positionForRestart = positionMs
        val requestResume = resumePlaying
        val recovered = runCatching {
            player.prepare()
            val hasItem = player.mediaItemCount > 0 && player.currentMediaItemIndex >= 0
            if (hasItem) player.seekTo(player.currentMediaItemIndex, positionForRestart)
            player.playWhenReady = requestResume
            true
        }.onFailure { error -> Log.e(TAG, "GPU failure recovery could not resume playback", error) }
            .getOrDefault(false)
        publishGpuRecoveryMessage(GpuFailureRecoveryPolicy.userMessageRes(recovered))
        Log.i(
            TAG,
            "GPU failure recovery attempted; recovered=" + recovered +
                "; effectsDetached=" + detached +
                "; positionMs=" + positionMs
        )
    }

    /**
     * Lanczos changes the Media3 effect-graph structure, but ExoPlayer supports
     * replacing video effects while prepared and during playback. Let Media3
     * reconfigure its VideoFrameProcessor instead of stopping the player and
     * racing prepare/seek against track and surface callbacks.
     *
     * Parameter-only enhancement changes continue to update the existing
     * pipeline's AtomicReference and do not replace the effect list.
     */
    private fun applyEffectChain(
        player: ExoPlayer,
        effects: List<Effect>,
        hasLanczos: Boolean,
        lanczosTarget: VideoUpscaleTarget? = null,
        allowRebind: Boolean = true
    ): Boolean {
        val targetKey = lanczosTarget?.let { it.longEdge to it.shortEdge }
        val structuralChange = appliedLanczosEffect != hasLanczos ||
            appliedLanczosTarget != targetKey
        // Denoise/detail/profile changes only mutate the already-installed
        // pipeline's AtomicReference. Do not call setVideoEffects again for them.
        val stages = (if (effects.any { it === videoDenoisePipeline }) 1 else 0) or
            (if (effects.any { it === videoEnhancementPipeline }) 2 else 0)
        val pipelineIncluded = stages != 0
        if (!structuralChange &&
            stages == appliedEnhancementStages &&
            pipelineIncluded == videoEnhancementPipelineAttached &&
            AssVideoEffectRegistry.isAttached(player)
        ) return true

        // Detaching or attaching the OpenGL graph transitions between emptyList()
        // and the active shader pipeline; AssOverlayManager rebinds cleanly when needed.
        if (!AssVideoEffectRegistry.setAdditionalEffects(player, effects, allowRebind)) {
            return false
        }

        appliedLanczosEffect = hasLanczos
        appliedLanczosTarget = targetKey
        appliedEnhancementStages = stages
        videoEnhancementPipelineAttached = pipelineIncluded
        return true
    }

    /** Progress belongs to the playback service, so it continues after player UI closes. */
    private val progressListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                mediaSession?.player?.let(::rememberCurrentPlaybackMetadata)
            }
            // Replaying the same item after it reached the end is a new play.
            if (playbackState == Player.STATE_ENDED) {
                sleepTimer.onItemEnded()
                saveCurrentProgress()
                lastCountedMediaId = null
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            mediaSession?.player?.let(::rememberCurrentPlaybackMetadata)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                markCurrentItemStarted()
                startProgressPersistence()
            } else {
                progressJob?.cancel()
                progressJob = null
                saveCurrentProgress()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) saveCurrentProgress()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Retain metadata by media id so the outgoing item's final snapshot
            // remains correct regardless of callback ordering.
            mediaSession?.player?.let(::rememberCurrentPlaybackMetadata)

            // A repeated queue entry can have the same mediaId but is still a
            // distinct play session. Ignore only transitions that are not starts.
            val isNewQueuePlay = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            if (mediaItem?.mediaId != lastCountedMediaId || isNewQueuePlay) {
                lastCountedMediaId = null
                if (mediaSession?.player?.isPlaying == true) markCurrentItemStarted()
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) sleepTimer.onItemEnded()
            val oldId = oldPosition.mediaItem?.mediaId
            val newId = newPosition.mediaItem?.mediaId
            if (!oldId.isNullOrBlank() && oldId != newId) {
                val oldMetadata = playbackMetadataById[oldId]
                val oldDuration = oldMetadata?.durationMs ?: 0L
                val oldSpeed = oldMetadata?.speed ?: 1f
                saveProgressSnapshot(
                    oldId,
                    oldPosition.positionMs,
                    oldDuration,
                    oldSpeed
                )
            }
        }
    }

    /**
     * Persist playback checkpoints only while media is actually playing.
     * A paused/idle media session must not keep waking the process on a timer.
     */
    private fun startProgressPersistence() {
        if (progressJob?.isActive == true) return
        progressJob = serviceScope.launch {
            while (isActive) {
                delay(PROGRESS_SAVE_INTERVAL_MS)
                val player = mediaSession?.player ?: break
                if (!player.isPlaying) break
                // Wait for each checkpoint before scheduling another one. This
                // prevents a slow database from accumulating periodic save jobs.
                saveCurrentProgress()?.join()
            }
        }
    }

    private fun markCurrentItemStarted() {
        val mediaId = mediaSession?.player?.currentMediaItem?.mediaId ?: return
        if (mediaId == lastCountedMediaId) return
        lastCountedMediaId = mediaId
        saveCurrentProgress(markPlayed = true)
    }

    private fun rememberCurrentPlaybackMetadata(player: Player) {
        val mediaId = player.currentMediaItem?.mediaId ?: return
        playbackMetadataById[mediaId] = PlaybackMetadata(
            durationMs = player.duration.coerceAtLeast(0L),
            speed = player.playbackParameters.speed
        )
        while (playbackMetadataById.size > MAX_CACHED_PLAYBACK_METADATA) {
            val iterator = playbackMetadataById.keys.iterator()
            if (!iterator.hasNext()) break
            val eldestId = iterator.next()
            if (eldestId == mediaId) break
            iterator.remove()
        }
    }

    private fun saveCurrentProgress(markPlayed: Boolean = false): Job? {
        val player = mediaSession?.player ?: return null
        val mediaId = player.currentMediaItem?.mediaId ?: return null
        rememberCurrentPlaybackMetadata(player)
        val metadata = playbackMetadataById[mediaId]
        return saveProgressSnapshot(
            mediaId,
            player.currentPosition,
            metadata?.durationMs ?: player.duration.coerceAtLeast(0L),
            metadata?.speed ?: player.playbackParameters.speed,
            markPlayed
        )
    }

    private fun saveProgressSnapshot(
        mediaId: String,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
        markPlayed: Boolean = false
    ): Job {
        val saveJob = serviceScope.launch {
            progressSaveMutex.withLock {
                try {
                    mediaRepository.saveProgress(
                        mediaId = mediaId,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        speed = speed,
                        markPlayed = markPlayed
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Do not silently lose resume-point failures. Never log the media id/URI.
                    Log.e(TAG, "Could not persist playback progress", error)
                }
            }
        }
        lastProgressSaveJob = saveJob
        return saveJob
    }

    /** Tapping the notification reopens the app in its existing task. */
    private fun buildSessionActivityIntent(): PendingIntent {
        val intent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            SESSION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /**
     * Injects stored credentials for matching HTTPS requests.
     *
     * Credentials are added per-request instead of being embedded in the Uri so
     * they never appear in logs, in the MediaItem or in a redirect target.
     */
    private fun buildDataSourceFactory(): DataSource.Factory {
        val httpClient = OkHttpClient.Builder()
            // Refuse redirects so Authorization is never forwarded to another origin.
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val upstream = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(httpClient))
        val resolver = ResolvingDataSource.Resolver { dataSpec -> resolve(dataSpec) }
        val httpFactory = ResolvingDataSource.Factory(upstream, resolver)
        return DataSource.Factory {
            NetworkRoutingDataSource(this, profileStore, credentialVault, httpFactory)
        }
    }

    private fun resolve(dataSpec: DataSpec): DataSpec {
        val uri = dataSpec.uri
        // Generic HTTP playback would bypass the LAN-only DLNA validation path.
        // DLNA streams use malekdlna-http and are separately host/network constrained.
        validatePlaybackTransportScheme(uri.scheme)
        // Only WebDAV over HTTPS receives credentials, and only to the stored host.
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null) return dataSpec

        val requestPath = uri.path.orEmpty().ifBlank { "/" }
        val profiles = cachedWebDavProfiles ?: synchronized(this) {
            cachedWebDavProfiles ?: profileStore.load()
                .filter { it.protocol == NetworkProtocol.WEBDAV }
                .also { cachedWebDavProfiles = it }
        }
        // Several WebDAV accounts may share one authority. Restrict each profile
        // to its own root and choose the most specific matching root.
        val profile = profiles.asSequence()
            .filter {
                it.host.equals(uri.host, ignoreCase = true) &&
                    it.port == (if (uri.port == -1) 443 else uri.port) &&
                    isWithinWebDavRoot(requestPath, it.rootPath)
            }
            .maxByOrNull { normalizeWebDavRoot(it.rootPath)?.length ?: 0 }
            ?: return dataSpec

        // Never downgrade a configured WebDAV profile to an unauthenticated request.
        val credentials = credentialVault.load(profile.id)
            ?: throw IOException(getString(R.string.webdav_credentials_missing))

        val authorization = Credentials.basic(
            credentials.first,
            credentials.second,
            StandardCharsets.UTF_8
        )
        val headers = dataSpec.httpRequestHeaders
            .filterKeys { !it.equals("Authorization", ignoreCase = true) } +
            ("Authorization" to authorization)
        return dataSpec.buildUpon()
            .setHttpRequestHeaders(headers)
            .build()
    }

    private fun normalizeWebDavRoot(path: String): String? {
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.any { it == "." || it == ".." || '\\' in it }) return null
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    private fun isWithinWebDavRoot(requestPath: String, rootPath: String): Boolean {
        // Reject traversal rather than allowing a URI such as /share/../private
        // to inherit credentials from the /share profile.
        val root = normalizeWebDavRoot(rootPath) ?: return false
        val path = normalizeWebDavRoot(requestPath) ?: return false
        return root == "/" || path == root || path.startsWith("$root/")
    }

    private data class PlaybackMetadata(val durationMs: Long, val speed: Float)

    private companion object {
        const val TAG = "MalekPlayPlayback"
        const val MAX_CACHED_PLAYBACK_METADATA = 16
        const val SESSION_REQUEST_CODE = 1001
        const val PROGRESS_SAVE_INTERVAL_MS = 15_000L
        const val VIDEO_DIAGNOSTICS_LOG_INTERVAL_MS = 10_000L
    }
}
