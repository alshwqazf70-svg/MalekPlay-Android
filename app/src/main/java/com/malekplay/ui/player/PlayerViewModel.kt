package com.malekplay.ui.player

import android.content.ComponentName
import android.util.Log
import android.content.Context
import android.os.Bundle
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.malekplay.data.local.entity.BookmarkEntity
import com.malekplay.data.local.entity.TrackPreferenceEntity
import com.malekplay.data.repository.MediaRepository
import com.malekplay.data.repository.UserDataRepository
import com.malekplay.domain.model.LibraryItem
import com.malekplay.domain.model.MediaItem as DomainMedia
import com.malekplay.data.preferences.SettingsRepository
import com.malekplay.domain.model.PlayerSettings
import com.malekplay.network.DiscoveredNetworkDevice
import com.malekplay.network.DlnaRendererClient
import com.malekplay.network.OnlineSubtitle
import com.malekplay.network.OnlineSubtitleRepository
import com.malekplay.network.TvEpisodeGuide
import com.malekplay.network.SubtitleErrorMapper
import com.malekplay.network.SubtitlePipelineStage
import com.malekplay.network.SubtitleQueryCleaner
import com.malekplay.player.LocalSubtitleResolver
import com.malekplay.player.PipController
import com.malekplay.player.PlaybackService
import com.malekplay.player.PlaybackSleepTimer
import com.malekplay.player.SleepTimerState
import com.malekplay.player.cast.DlnaPlaybackController
import com.malekplay.player.cast.WebCastItem
import com.malekplay.player.cast.WebCastRegistry
import com.malekplay.player.cast.WebCastRemoteCommand
import com.malekplay.player.PlaybackVideoEffects
import com.malekplay.player.effects.VideoEnhancementProfile
import com.malekplay.player.PlaybackValuePolicy
import com.malekplay.player.PlayerQueueNavigationPolicy
import com.malekplay.player.mediaItemFromUri
import com.malekplay.player.audio.AudioEffectsController
import com.malekplay.player.toMedia3Item
import com.malekplay.safety.ParentalControlManager
import com.malekplay.translation.SubtitleTranslationEngine
import com.malekplay.translation.SrtSubtitleParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/** A selectable audio or text track surfaced from the current Tracks info. */
data class TrackDescriptor(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val mimeType: String?,
    val selected: Boolean,
    val stableId: String?
)

/** Current remote-renderer session state surfaced to the video player UI. */
data class DlnaPlaybackState(
    val activeDevice: DiscoveredNetworkDevice? = null,
    val isPlaying: Boolean = false,
    val isConnecting: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isConnected: Boolean = true,
    val errorMessage: String? = null,
    val volumePercent: Int? = null,
    val isMuted: Boolean = false,
    val capabilities: DlnaRendererClient.RendererCapabilities = DlnaRendererClient.RendererCapabilities()
)

/** Live codec/format telemetry shown in the "Playback info" sheet. */
data class PlaybackStats(
    val videoCodec: String = "—",
    val videoMimeType: String? = null,
    val videoDecoderName: String? = null,
    val videoDecoderError: String? = null,
    val videoDecoderAcceleration: com.malekplay.core.ui.util.DecoderInfo.Acceleration =
        com.malekplay.core.ui.util.DecoderInfo.Acceleration.UNKNOWN,
    val videoCodecs: String? = null,
    val videoColorTransfer: Int? = null,
    val width: Int = 0,
    val height: Int = 0,
    val frameRate: Float = 0f,
    val bitrate: Long = 0L,
    val audioCodec: String = "—",
    val audioChannels: Int = 0,
    val audioSampleRate: Int = 0,
    val containerBitrate: Long = 0L
)

data class VideoEnhancementDiagnostics(
    val bridgeAttached: Boolean = false,
    val upscalingSubmitted: Boolean = false,
    val denoiseDraws: Long = 0L,
    val detailDraws: Long = 0L,
    val totalShaderDraws: Long = 0L,
    val lastEffect: String = "none",
    val lastFailure: String? = null,
    val lastPresentationTimeUs: Long = -1L,
    val rendererFrames: Long = 0L,
    val averageProcessingOffsetUs: Long = 0L,
    val droppedFrames: Long = 0L,
    val upscalingEnabled: Boolean = false,
    val noiseReductionEnabled: Boolean = false,
    val vibranceEnabled: Boolean = false,
    val aiBoostEnabled: Boolean = false,
    val bypassed: Boolean = false,
    val customMode: Boolean = false,
    val effectiveProfile: VideoEnhancementProfile = VideoEnhancementProfile.BALANCED,
    val downgradeReason: String? = null,
    val detailStrength: Float = 1.00f,
    val denoiseStrength: Float = 0.34f,
    val contrastBoost: Float = 0.16f,
    val vibranceStrength: Float = 0.08f,
    val programCreations: Long = 0L,
    val configureCalls: Long = 0L,
    val drawFrameCalls: Long = 0L,
    val drawFrameSuccesses: Long = 0L,
    val configuredWidth: Int = 0,
    val configuredHeight: Int = 0,
    val pipelineStage: String = "not_started",
    val renderedFirstFrames: Long = 0L,
    val lastRenderedOutput: String = "none",
    val lastRenderedFirstFrameTimeMs: Long = -1L,
    val upscaleSkipReason: String? = null,
    val lowResBoost: Float = 0f,
    /** Display magnification of the decoded frame; 1.0 means native size. */
    val coverage: Float = 0f,
    /** Frame size the decision used, filled from the decoder when needed. */
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    /** Pixel box the frame is presented in. */
    val displayWidth: Int = 0,
    val displayHeight: Int = 0
)
@UnstableApi
@HiltViewModel
class PlayerViewModel @Inject constructor(
    @ApplicationContext private val app: Context,
    private val mediaRepository: MediaRepository,
    private val userDataRepository: UserDataRepository,
    val audioEffects: AudioEffectsController,
    val pipController: PipController,
    private val onlineSubtitleRepository: OnlineSubtitleRepository,
    private val subtitleTranslationEngine: SubtitleTranslationEngine,
    private val dlnaPlaybackController: DlnaPlaybackController,
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    private val _controller = MutableStateFlow<MediaController?>(null)
    private val _dlnaPlayback = MutableStateFlow(DlnaPlaybackState())
    private val dlnaDeviceAnnouncements = DlnaDeviceAnnouncements()
    val dlnaPlayback: StateFlow<DlnaPlaybackState> = _dlnaPlayback.asStateFlow()
    val controller: StateFlow<MediaController?> = _controller.asStateFlow()

    private val _connectionError = MutableStateFlow(false)
    val connectionError: StateFlow<Boolean> = _connectionError.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _bufferedMs = MutableStateFlow(0L)
    val bufferedMs: StateFlow<Long> = _bufferedMs.asStateFlow()

    private val _speed = MutableStateFlow(1f)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    /**
     * Honest next/previous availability.
     *
     * These are read from the live player instead of being derived in the UI
     * from the domain queue: `_queue` is empty for single-file and cast
     * playback while the player can still hold several media items, and it is
     * stale after a transition. Deriving the buttons from the same facts the
     * action uses is what stops an enabled button from doing nothing.
     */
    private val _canSeekToNextItem = MutableStateFlow(false)
    val canSeekToNextItem: StateFlow<Boolean> = _canSeekToNextItem.asStateFlow()

    private val _canSeekToPreviousItem = MutableStateFlow(false)
    val canSeekToPreviousItem: StateFlow<Boolean> = _canSeekToPreviousItem.asStateFlow()

    /** One-shot user explanation when a next/previous tap cannot be honoured. */
    private val _queueNavigationMessage = MutableStateFlow<String?>(null)
    val queueNavigationMessage: StateFlow<String?> = _queueNavigationMessage.asStateFlow()

    private val _queueSize = MutableStateFlow(0)
    val queueSize: StateFlow<Int> = _queueSize.asStateFlow()

    /** Current media identity exposed for lightweight UI surfaces such as the mini player. */
    private val _currentItemId = MutableStateFlow<String?>(null)
    val currentItemId: StateFlow<String?> = _currentItemId.asStateFlow()

    private val _audioTracks = MutableStateFlow<List<TrackDescriptor>>(emptyList())
    val audioTracks: StateFlow<List<TrackDescriptor>> = _audioTracks.asStateFlow()

    private val _textTracks = MutableStateFlow<List<TrackDescriptor>>(emptyList())
    val textTracks: StateFlow<List<TrackDescriptor>> = _textTracks.asStateFlow()

    private val _textTrackDisabled = MutableStateFlow(false)
    val textTrackDisabled: StateFlow<Boolean> = _textTrackDisabled.asStateFlow()

    private val _stats = MutableStateFlow(PlaybackStats())
    private val _videoUpscalingEnabled = MutableStateFlow(false)
    val videoUpscalingEnabled: StateFlow<Boolean> = _videoUpscalingEnabled.asStateFlow()
    private val _videoNoiseReductionEnabled = MutableStateFlow(false)
    val videoNoiseReductionEnabled: StateFlow<Boolean> = _videoNoiseReductionEnabled.asStateFlow()
    private val _videoVibranceEnabled = MutableStateFlow(false)
    val videoVibranceEnabled: StateFlow<Boolean> = _videoVibranceEnabled.asStateFlow()
    private val _videoEnhancementBypassed = MutableStateFlow(false)
    val videoEnhancementBypassed: StateFlow<Boolean> = _videoEnhancementBypassed.asStateFlow()
    private val _videoEnhancementCustomMode = MutableStateFlow(false)
    val videoEnhancementCustomMode: StateFlow<Boolean> = _videoEnhancementCustomMode.asStateFlow()
    private val _videoEnhancementProfile = MutableStateFlow(VideoEnhancementProfile.BALANCED)
    val videoEnhancementProfile: StateFlow<VideoEnhancementProfile> = _videoEnhancementProfile.asStateFlow()
    private val _videoEffectiveProfile = MutableStateFlow(VideoEnhancementProfile.BALANCED)
    val videoEffectiveProfile: StateFlow<VideoEnhancementProfile> = _videoEffectiveProfile.asStateFlow()
    private val _videoDowngradeReason = MutableStateFlow<String?>(null)
    val videoDowngradeReason: StateFlow<String?> = _videoDowngradeReason.asStateFlow()
    private val _videoUpscalingError = MutableStateFlow<String?>(null)
    // GPU-pipeline recovery report from PlaybackService. Exposed as one-shot
    // text so the player can tell the viewer that playback continued without the
    // shader chain instead of leaving them on a frozen picture.
    private val _gpuRecoveryMessage = MutableStateFlow<String?>(null)
    val gpuRecoveryMessage: StateFlow<String?> = _gpuRecoveryMessage.asStateFlow()
    private val gpuRecoveryCounter = GpuRecoveryCounter()
    private val _videoEnhancementDiagnostics = MutableStateFlow(VideoEnhancementDiagnostics())
    val videoEnhancementDiagnostics: StateFlow<VideoEnhancementDiagnostics> = _videoEnhancementDiagnostics.asStateFlow()
    val videoUpscalingError: StateFlow<String?> = _videoUpscalingError.asStateFlow()
    val stats: StateFlow<PlaybackStats> = _stats.asStateFlow()

    private val _playerError = MutableStateFlow<String?>(null)
    val playerError: StateFlow<String?> = _playerError.asStateFlow()

    /**
     * The last message produced by the *playback* error listener.
     *
     * `_playerError` is shared with subtitle and kids-mode messages, which must
     * survive a READY transition. Comparing against this field lets the recovery
     * path clear only the playback banner it owns.
     */
    private var playbackFailureMessage: String? = null

    private val _onlineSubtitleResults = MutableStateFlow<List<OnlineSubtitle>>(emptyList())
    val onlineSubtitleResults: StateFlow<List<OnlineSubtitle>> = _onlineSubtitleResults.asStateFlow()
    private val _onlineSubtitleEpisodeGuide = MutableStateFlow<TvEpisodeGuide?>(null)
    val onlineSubtitleEpisodeGuide: StateFlow<TvEpisodeGuide?> = _onlineSubtitleEpisodeGuide.asStateFlow()
    private val _onlineSubtitleGuideLoading = MutableStateFlow(false)
    val onlineSubtitleGuideLoading: StateFlow<Boolean> = _onlineSubtitleGuideLoading.asStateFlow()
    private val _onlineSubtitleGuideError = MutableStateFlow<String?>(null)
    val onlineSubtitleGuideError: StateFlow<String?> = _onlineSubtitleGuideError.asStateFlow()
    private var onlineSubtitleGuideRequestId = 0L
    private val _onlineSubtitleLoading = MutableStateFlow(false)
    val onlineSubtitleLoading: StateFlow<Boolean> = _onlineSubtitleLoading.asStateFlow()
    private val _onlineSubtitleError = MutableStateFlow<String?>(null)
    val onlineSubtitleError: StateFlow<String?> = _onlineSubtitleError.asStateFlow()
    private val _onlineSubtitleCredentialsReady = MutableStateFlow(onlineSubtitleRepository.hasCredentials())
    val onlineSubtitleCredentialsReady: StateFlow<Boolean> = _onlineSubtitleCredentialsReady.asStateFlow()
    private val _onlineSubtitleKeyStatus = MutableStateFlow(
        onlineSubtitleRepository.hasSubdlKey() to onlineSubtitleRepository.hasWebsiteKey()
    )
    val onlineSubtitleKeyStatus: StateFlow<Pair<Boolean, Boolean>> = _onlineSubtitleKeyStatus.asStateFlow()
    private val _onlineSubtitlePreviewKey = MutableStateFlow<String?>(null)
    val onlineSubtitlePreviewKey: StateFlow<String?> = _onlineSubtitlePreviewKey.asStateFlow()
    private val _onlineSubtitlePreviewLines = MutableStateFlow<List<String>>(emptyList())
    val onlineSubtitlePreviewLines: StateFlow<List<String>> = _onlineSubtitlePreviewLines.asStateFlow()
    private val _onlineSubtitlePreviewLoading = MutableStateFlow(false)
    val onlineSubtitlePreviewLoading: StateFlow<Boolean> = _onlineSubtitlePreviewLoading.asStateFlow()
    private val _onlineSubtitlePreviewError = MutableStateFlow<String?>(null)
    val onlineSubtitlePreviewError: StateFlow<String?> = _onlineSubtitlePreviewError.asStateFlow()

    private val _subtitleTranslationAvailable = MutableStateFlow(false)
    val subtitleTranslationAvailable: StateFlow<Boolean> = _subtitleTranslationAvailable.asStateFlow()
    private val _subtitleTranslationLoading = MutableStateFlow(false)
    val subtitleTranslationLoading: StateFlow<Boolean> = _subtitleTranslationLoading.asStateFlow()
    private val _subtitleTranslationError = MutableStateFlow<String?>(null)
    val subtitleTranslationError: StateFlow<String?> = _subtitleTranslationError.asStateFlow()
    private val _subtitleTranslationCompletedCues = MutableStateFlow(0)
    val subtitleTranslationCompletedCues: StateFlow<Int> = _subtitleTranslationCompletedCues.asStateFlow()
    private val _subtitleTranslationTotalCues = MutableStateFlow(0)
    val subtitleTranslationTotalCues: StateFlow<Int> = _subtitleTranslationTotalCues.asStateFlow()
    private var subtitleTranslationJob: Job? = null
    private var subtitleTranslationGeneration: Long = 0L
    private var translationSourceSubtitleUri: Uri? = null
    private var pendingExternalSubtitleMediaId: String? = null
    private var pendingExternalSubtitleId: String? = null
    private var pendingExternalSubtitleLabel: String? = null
    private var onlineSubtitleSearchJob: Job? = null
    private var onlineSubtitleSearchGeneration: Long = 0L
    private val onlineSubtitleDownload = MediaScopedJob(viewModelScope) { currentMediaId }
    private var onlineSubtitlePreviewJob: Job? = null
    private var onlineSubtitlePreviewGeneration: Long = 0L
    private var playbackGeneration: Long = 0L

    private val _sleepTimerState = MutableStateFlow(SleepTimerState())
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()

    private val _abStartMs = MutableStateFlow<Long?>(null)
    val abStartMs: StateFlow<Long?> = _abStartMs.asStateFlow()

    private val _abEndMs = MutableStateFlow<Long?>(null)
    val abEndMs: StateFlow<Long?> = _abEndMs.asStateFlow()

    /** Queue of items handed to the player, kept so the UI can render "up next". */
    private val _queue = MutableStateFlow<List<DomainMedia>>(emptyList())
    val queue: StateFlow<List<DomainMedia>> = _queue.asStateFlow()

    val favouriteIds: StateFlow<Set<String>> = userDataRepository.observeFavouriteIds()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val parentalControl by lazy(LazyThreadSafetyMode.NONE) { ParentalControlManager(app) }
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var savedEnhancementApplied = false
    private var tickerJob: Job? = null
    private var videoDiagnosticsPollingJob: Job? = null
    private var dlnaPollingJob: Job? = null
    private val dlnaCommandMutex = Mutex()
    private var dlnaSessionGeneration = 0L
    private var lastGroups: List<Tracks.Group> = emptyList()
    private var currentMediaId: String? = null
    private var videoEffectStateGeneration = 0L
    private val restoredTrackPreferenceIds = mutableSetOf<String>()
    private val trackPreferenceRestoreInFlight = mutableSetOf<String>()
    private val trackPreferencesByMediaId = mutableMapOf<String, TrackPreferenceEntity?>()

    // ---------------------------------------------------------- lifecycle

    init {
        connect()
        observeWebCastCommands()
    }

    private fun observeWebCastCommands() {
        viewModelScope.launch {
            WebCastRegistry.commands.collect { command ->
                val player = _controller.value ?: return@collect
                when (command) {
                    WebCastRemoteCommand.Play -> player.play()
                    WebCastRemoteCommand.Pause -> player.pause()
                    is WebCastRemoteCommand.Seek -> player.seekTo(command.positionMs.coerceAtLeast(0L))
                    WebCastRemoteCommand.Next -> seekToNext()
                    WebCastRemoteCommand.Previous -> seekToPrevious()
                    is WebCastRemoteCommand.SelectIndex -> {
                        if (command.index in 0 until player.mediaItemCount) {
                            player.seekTo(command.index, 0L)
                            player.play()
                        }
                    }
                }
            }
        }
    }

    /** Idempotent: repeated calls are safe and a failed attempt can be retried. */
    fun connect() {
        if (_controller.value != null) return
        // Keep a completed future until its main-thread listener has published
        // the controller or reported failure; otherwise a second connect can
        // replace it before that callback runs and orphan its MediaController.
        if (controllerFuture != null) return

        _connectionError.value = false
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token)
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                    if (_controller.value === controller) {
                        _sleepTimerState.value = PlaybackSleepTimer.read(extras)
                        refreshStats()
                    }
                }
            }).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                if (controllerFuture !== future) return@addListener
                val connected = runCatching { future.get() }.getOrNull()
                if (connected != null) {
                    connected.addListener(playerListener)
                    _controller.value = connected
                    _sleepTimerState.value = PlaybackSleepTimer.read(connected.sessionExtras)
                    currentMediaId = connected.currentMediaItem?.mediaId
                    _connectionError.value = false
                    _isPlaying.value = connected.isPlaying
                    publishPlayerSnapshot(connected)
                    publishQueueNavigationAvailability(connected)
                    // The first snapshot synchronizes with the service without replaying old notices.
                    gpuRecoveryCounter.reset()
                    _gpuRecoveryMessage.value = null
                    refreshVideoEffectState()
                    restoreRememberedEnhancement()
                    if (connected.isPlaying) startTicker()
                } else {
                    // Clear so a later connect() can retry instead of returning early.
                    controllerFuture = null
                    _connectionError.value = true
                }
            },
            ContextCompat.getMainExecutor(app)
        )
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                startTicker()
            } else {
                tickerJob?.cancel()
                tickerJob = null
                _controller.value?.let(::publishPlayerSnapshot)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _isBuffering.value = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_READY) {
                // A service-side GPU recovery resumes by re-preparing the item.
                // Once it reaches READY again the player is demonstrably alive, so
                // the "could not play this video" banner from the original error
                // is no longer true and must not outlive the recovery.
                val stalePlaybackFailure = playbackFailureMessage
                if (stalePlaybackFailure != null && _playerError.value == stalePlaybackFailure) {
                    _playerError.value = null
                }
                playbackFailureMessage = null
                refreshTracks()
                refreshStats()
                // Lanczos graph rebuilds call prepare(); pull the service's fresh
                // renderer/effect counters as soon as the rebuilt graph is ready.
                refreshVideoEffectState()
            }
        }

        /**
         * Queue shape changes (playlist replaced, item replaced for a subtitle,
         * cast session switch) move the boundary of "next"/"previous". Refresh
         * the honest button state instead of letting it go stale.
         */
        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            refreshQueueNavigationAvailability()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            _positionMs.value = newPosition.positionMs
            applyAbBounds(newPosition.positionMs)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // GPU upscaling is an explicit per-video action, never an implicit
            // background setting carried into the next item.
            _videoUpscalingEnabled.value = false
            _videoNoiseReductionEnabled.value = false
            // The player already points at the new item here. Do not save its
            // position under the previous item's id.
            val nextMediaId = mediaItem?.mediaId
            if (nextMediaId != currentMediaId) {
                if (_dlnaPlayback.value.activeDevice != null) stopDlnaPlayback()
                nextMediaId?.let(restoredTrackPreferenceIds::remove)
                clearSubtitleTranslationSource()
                clearOnlineSubtitleState()
            }
            currentMediaId = nextMediaId
            _stats.value = PlaybackStats()
            _currentItemId.value = nextMediaId
            // An error belongs to the item that produced it: carrying the banner
            // into the next episode made a healthy video look broken.
            _playerError.value = null
            playbackFailureMessage = null
            _currentIndex.value = _controller.value?.currentMediaItemIndex ?: 0
            _queueSize.value = _controller.value?.mediaItemCount ?: 0
            refreshQueueNavigationAvailability()
            refreshVideoEffectState()
            if (WebCastRegistry.state.value.running) syncWebCastQueue()
            // Favourite state is already observed as a single StateFlow above;
            // querying the repository on every queue transition was unused work.
        }

        override fun onTracksChanged(tracks: Tracks) {
            refreshTracks(tracks)
            if (tracks.groups.none { it.isSelected && it.type == C.TRACK_TYPE_VIDEO }) {
                _videoUpscalingEnabled.value = false
                _videoNoiseReductionEnabled.value = false
            }
            refreshVideoEffectState()
        }

        override fun onDeviceInfoChanged(deviceInfo: androidx.media3.common.DeviceInfo) {
            if (deviceInfo.playbackType == androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_REMOTE) {
                _videoUpscalingEnabled.value = false
                _videoNoiseReductionEnabled.value = false
            }
            refreshVideoEffectState()
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            _speed.value = playbackParameters.speed
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            _repeatMode.value = repeatMode
            refreshQueueNavigationAvailability()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            _shuffleEnabled.value = shuffleModeEnabled
            refreshQueueNavigationAvailability()
        }

        override fun onPlayerError(error: PlaybackException) {
            // Keep the full codec/renderer cause in Logcat for diagnosis, but
            // never expose raw MediaCodec internals to the viewer.
            // Media3 exceptions can include source Uris and local file paths.
            // Keep diagnostics to the stable error code rather than logging raw
            // exception messages or stack traces that may expose private paths.
            val causeTypes = generateSequence(error.cause) { it.cause }
                .take(6)
                .joinToString(" <- ") { it.javaClass.simpleName }
            Log.e(
                LOG_TAG,
                "Playback failed: code=${error.errorCodeName}, causes=${causeTypes.ifBlank { "none" }}"
            )
            val playbackFailure =
                app.getString(com.malekplay.R.string.error_playback_failed)
            playbackFailureMessage = playbackFailure
            _playerError.value = playbackFailure
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            audioEffects.attach(audioSessionId)
        }
    }

    private fun publishPlayerSnapshot(player: Player) {
        val pos = player.currentPosition
        val dur = player.duration.coerceAtLeast(0L)
        val idx = player.currentMediaItemIndex
        _positionMs.value = pos
        _durationMs.value = dur
        _bufferedMs.value = player.bufferedPosition
        _currentIndex.value = idx
        _queueSize.value = player.mediaItemCount
        _currentItemId.value = player.currentMediaItem?.mediaId
        if (WebCastRegistry.state.value.running) {
            WebCastRegistry.updatePlaybackSnapshot(
                activeIndex = idx,
                positionMs = pos,
                durationMs = dur,
                isPlaying = player.isPlaying
            )
        }
    }

    /** The UI ticker exists only during active playback, never while paused or idle. */
    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = viewModelScope.launch {
            var diagnosticPolls = 0
            while (isActive) {
                val player = _controller.value ?: break
                if (!player.isPlaying) {
                    publishPlayerSnapshot(player)
                    refreshVideoEffectState()
                    break
                }
                publishPlayerSnapshot(player)
                if (++diagnosticPolls % 4 == 0) refreshVideoEffectState()
                delay(TICK_INTERVAL_MS)
            }
        }
    }


    /**
     * Diagnostics are sampled only while their sheet is visible. Polling remains
     * active while paused so counters and delayed first-frame state do not freeze.
     */
    fun setVideoDiagnosticsVisible(visible: Boolean) {
        if (!visible) {
            videoDiagnosticsPollingJob?.cancel()
            videoDiagnosticsPollingJob = null
            return
        }
        refreshVideoEffectState()
        if (videoDiagnosticsPollingJob?.isActive == true) return
        videoDiagnosticsPollingJob = viewModelScope.launch {
            while (isActive) {
                delay(VIDEO_DIAGNOSTICS_POLL_INTERVAL_MS)
                refreshVideoEffectState()
            }
        }
    }

    /**
     * The playback service owns the real effect state. Re-read it after route, track,
     * item, and command changes so automatic safety shutdowns cannot leave stale UI toggles.
     */
    private fun refreshVideoEffectState() {
        val player = _controller.value ?: return
        val generation = ++videoEffectStateGeneration
        val future = runCatching {
            player.sendCustomCommand(PlaybackVideoEffects.STATE_COMMAND, Bundle.EMPTY)
        }.getOrNull() ?: return
        future.addListener(
            {
                if (generation != videoEffectStateGeneration) return@addListener
                val result = runCatching { future.get() }.getOrNull() ?: return@addListener
                if (result.resultCode != SessionResult.RESULT_SUCCESS) return@addListener
                publishVideoEffectState(result.extras)
            },
            ContextCompat.getMainExecutor(app)
        )
    }

    /**
     * Applies a service state bundle to the UI flows.
     *
     * Every custom-command response already carries the authoritative bundle,
     * so listeners publish it directly instead of sending a second
     * ACTION_GET_STATE round trip that returned the same values.
     */
    private fun publishVideoEffectState(state: Bundle) {
        val upscaling = state.getBoolean(PlaybackVideoEffects.KEY_STATE_UPSCALING, false)
        val denoise = state.getBoolean(PlaybackVideoEffects.KEY_STATE_NOISE_REDUCTION, false)
        val vibrance = state.getBoolean(PlaybackVideoEffects.KEY_STATE_VIBRANCE, false)
        val aiBoost = state.getBoolean(PlaybackVideoEffects.KEY_STATE_AI_BOOST, false)
        val bypassed = state.getBoolean(PlaybackVideoEffects.KEY_STATE_BYPASSED, false)
        val customMode = state.getBoolean(PlaybackVideoEffects.KEY_STATE_CUSTOM_MODE, false)
        val profile = VideoEnhancementProfile.fromWireValue(
            state.getString(PlaybackVideoEffects.KEY_STATE_PROFILE)
        )
        val effectiveProfile = VideoEnhancementProfile.fromWireValue(
            state.getString(PlaybackVideoEffects.KEY_STATE_EFFECTIVE_PROFILE)
        )
        val downgradeReason = state.getString(PlaybackVideoEffects.KEY_STATE_DOWNGRADE_REASON)
        val gpuRecoveryCount = if (state.containsKey(PlaybackVideoEffects.KEY_STATE_GPU_RECOVERY_COUNT)) {
            state.getInt(PlaybackVideoEffects.KEY_STATE_GPU_RECOVERY_COUNT)
        } else null
        if (gpuRecoveryCounter.update(gpuRecoveryCount)) {
            _gpuRecoveryMessage.value =
                state.getString(PlaybackVideoEffects.KEY_STATE_GPU_RECOVERY_MESSAGE)
        }
        _videoUpscalingEnabled.value = upscaling
        _videoNoiseReductionEnabled.value = denoise
        _videoVibranceEnabled.value = vibrance
        _videoEnhancementBypassed.value = bypassed
        _videoEnhancementCustomMode.value = customMode
        _videoEnhancementProfile.value = profile
        _videoEffectiveProfile.value = effectiveProfile
        _videoDowngradeReason.value = downgradeReason
        _videoEnhancementDiagnostics.value = VideoEnhancementDiagnostics(
            bridgeAttached = state.getBoolean(PlaybackVideoEffects.KEY_DIAG_BRIDGE_ATTACHED, false),
            upscalingSubmitted = state.getBoolean(PlaybackVideoEffects.KEY_DIAG_UPSCALE_SUBMITTED, false),
            denoiseDraws = state.getLong(PlaybackVideoEffects.KEY_DIAG_DENOISE_DRAWS, 0L),
            detailDraws = state.getLong(PlaybackVideoEffects.KEY_DIAG_DETAIL_DRAWS, 0L),
            totalShaderDraws = state.getLong(PlaybackVideoEffects.KEY_DIAG_TOTAL_DRAWS, 0L),
            lastEffect = state.getString(PlaybackVideoEffects.KEY_DIAG_LAST_EFFECT).orEmpty(),
            lastFailure = state.getString(PlaybackVideoEffects.KEY_DIAG_LAST_FAILURE),
            lastPresentationTimeUs = state.getLong(PlaybackVideoEffects.KEY_DIAG_LAST_PTS_US, -1L),
            rendererFrames = state.getLong(PlaybackVideoEffects.KEY_DIAG_RENDERER_FRAMES, 0L),
            averageProcessingOffsetUs = state.getLong(PlaybackVideoEffects.KEY_DIAG_AVG_OFFSET_US, 0L),
            droppedFrames = state.getLong(PlaybackVideoEffects.KEY_DIAG_DROPPED_FRAMES, 0L),
            upscalingEnabled = upscaling,
            noiseReductionEnabled = denoise,
            vibranceEnabled = vibrance,
            aiBoostEnabled = aiBoost,
            bypassed = bypassed,
            customMode = customMode,
            effectiveProfile = effectiveProfile,
            downgradeReason = downgradeReason,
            detailStrength = state.getFloat(PlaybackVideoEffects.KEY_STATE_DETAIL_STRENGTH, effectiveProfile.detailStrength),
            denoiseStrength = state.getFloat(PlaybackVideoEffects.KEY_STATE_DENOISE_STRENGTH, effectiveProfile.denoiseStrength),
            contrastBoost = state.getFloat(PlaybackVideoEffects.KEY_STATE_CONTRAST_BOOST, effectiveProfile.contrastBoost),
            vibranceStrength = state.getFloat(PlaybackVideoEffects.KEY_STATE_VIBRANCE_STRENGTH, effectiveProfile.vibranceStrength),
            programCreations = state.getLong(PlaybackVideoEffects.KEY_DIAG_PROGRAM_CREATIONS, 0L),
            configureCalls = state.getLong(PlaybackVideoEffects.KEY_DIAG_CONFIGURE_CALLS, 0L),
            drawFrameCalls = state.getLong(PlaybackVideoEffects.KEY_DIAG_DRAW_FRAME_CALLS, 0L),
            drawFrameSuccesses = state.getLong(PlaybackVideoEffects.KEY_DIAG_DRAW_FRAME_SUCCESSES, 0L),
            configuredWidth = state.getInt(PlaybackVideoEffects.KEY_DIAG_CONFIGURED_WIDTH, 0),
            configuredHeight = state.getInt(PlaybackVideoEffects.KEY_DIAG_CONFIGURED_HEIGHT, 0),
            pipelineStage = state.getString(PlaybackVideoEffects.KEY_DIAG_PIPELINE_STAGE).orEmpty(),
            renderedFirstFrames = state.getLong(PlaybackVideoEffects.KEY_DIAG_RENDERED_FIRST_FRAMES, 0L),
            lastRenderedOutput = state.getString(PlaybackVideoEffects.KEY_DIAG_LAST_RENDERED_OUTPUT).orEmpty(),
            lastRenderedFirstFrameTimeMs = state.getLong(PlaybackVideoEffects.KEY_DIAG_LAST_RENDER_TIME_MS, -1L),
            upscaleSkipReason = state.getString(PlaybackVideoEffects.KEY_DIAG_UPSCALE_REASON),
            lowResBoost = state.getFloat(PlaybackVideoEffects.KEY_DIAG_LOW_RES_BOOST, 0f),
            coverage = state.getFloat(PlaybackVideoEffects.KEY_DIAG_COVERAGE, 0f),
            sourceWidth = state.getInt(PlaybackVideoEffects.KEY_DIAG_SOURCE_WIDTH, 0),
            sourceHeight = state.getInt(PlaybackVideoEffects.KEY_DIAG_SOURCE_HEIGHT, 0),
            displayWidth = state.getInt(PlaybackVideoEffects.KEY_DIAG_DISPLAY_WIDTH, 0),
            displayHeight = state.getInt(PlaybackVideoEffects.KEY_DIAG_DISPLAY_HEIGHT, 0)
        )
    }

    /**
     * Publishes the state bundle returned by a command response and invalidates
     * any older in-flight ACTION_GET_STATE answer so they cannot overwrite it.
     */
    private fun publishVideoEffectStateFromCommand(state: Bundle?) {
        if (state == null) return
        videoEffectStateGeneration++
        publishVideoEffectState(state)
    }

    /** Reports the visible output, not a Google session's redirected decoder input. */
    fun reportVideoOutputGeometry(
        observing: Boolean, width: Int = 0, height: Int = 0, displayWidth: Int = 0, displayHeight: Int = 0
    ) {
        val player = _controller.value ?: return
        runCatching {
            player.sendCustomCommand(
                androidx.media3.session.SessionCommand(PlaybackVideoEffects.ACTION_OUTPUT_GEOMETRY, Bundle.EMPTY),
                Bundle().apply {
                    putBoolean(PlaybackVideoEffects.KEY_ENABLED, observing)
                    putInt(PlaybackVideoEffects.KEY_OUTPUT_WIDTH, width)
                    putInt(PlaybackVideoEffects.KEY_OUTPUT_HEIGHT, height)
                    putInt(PlaybackVideoEffects.KEY_DISPLAY_WIDTH, displayWidth)
                    putInt(PlaybackVideoEffects.KEY_DISPLAY_HEIGHT, displayHeight)
                }
            )
        }
    }

    /** Sends an explicit per-video effect toggle to the service that owns ExoPlayer. */
    fun setVideoUpscalingEnabled(enabled: Boolean) =
        setVideoEffectEnabled(PlaybackVideoEffects.ACTION_UPSCALING, enabled) { _videoUpscalingEnabled.value = it }

    fun setVideoNoiseReductionEnabled(enabled: Boolean) =
        setVideoEffectEnabled(PlaybackVideoEffects.ACTION_NOISE_REDUCTION, enabled) { _videoNoiseReductionEnabled.value = it }

    fun setVideoVibranceEnabled(enabled: Boolean) =
        setVideoEffectEnabled(PlaybackVideoEffects.ACTION_VIBRANCE, enabled) { _videoVibranceEnabled.value = it }

    fun setVideoEnhancementBypassed(bypassed: Boolean) =
        setVideoEffectEnabled(PlaybackVideoEffects.ACTION_COMPARISON_BYPASS, bypassed) { _videoEnhancementBypassed.value = it }

    fun setCustomVideoEnhancement(
        customMode: Boolean,
        denoiseStrength: Float,
        detailStrength: Float,
        contrastBoost: Float,
        vibranceStrength: Float
    ) {
        val player = _controller.value ?: return
        _videoUpscalingError.value = null
        val command = androidx.media3.session.SessionCommand(
            PlaybackVideoEffects.ACTION_CUSTOM_TUNING,
            Bundle.EMPTY
        )
        val args = Bundle().apply {
            putBoolean(PlaybackVideoEffects.KEY_CUSTOM_MODE, customMode)
            putFloat(PlaybackVideoEffects.KEY_DENOISE_STRENGTH, denoiseStrength)
            putFloat(PlaybackVideoEffects.KEY_DETAIL_STRENGTH, detailStrength)
            putFloat(PlaybackVideoEffects.KEY_CONTRAST_BOOST, contrastBoost)
            putFloat(PlaybackVideoEffects.KEY_VIBRANCE_STRENGTH, vibranceStrength)
        }
        val future = runCatching { player.sendCustomCommand(command, args) }.getOrNull() ?: return
        future.addListener(
            {
                val result = runCatching { future.get() }.getOrNull()
                if (result?.resultCode == SessionResult.RESULT_SUCCESS) {
                    _videoEnhancementCustomMode.value = customMode
                    publishVideoEffectStateFromCommand(result.extras)
                } else {
                    refreshVideoEffectState()
                }
            },
            ContextCompat.getMainExecutor(app)
        )
    }

    /**
     * Restores the enhancement configuration the viewer chose to remember.
     *
     * The service owns the effect graph, so it can only be restored after a
     * session is connected; before that every custom command has no target.
     * Called once per connection from the controller callback and guarded by
     * [savedEnhancementApplied] so the initial state refresh is not overwritten
     * again on later reconnects.
     */
    private fun restoreRememberedEnhancement() {
        if (savedEnhancementApplied) return
        savedEnhancementApplied = true
        viewModelScope.launch {
            val settings = runCatching {
                settingsRepository.settings.first()
            }.getOrNull() ?: return@launch
            if (_controller.value != null) applySavedVideoEnhancement(settings)
        }
    }

    private fun applySavedVideoEnhancement(settings: PlayerSettings) {
        if (!settings.rememberVideoEnhancement) return
        if (!settings.videoEnhancementEnabled) {
            setInternalGpuEnhancementEnabled(false)
            return
        }
        val profile = VideoEnhancementProfile.fromWireValue(settings.videoEnhancementProfile)
        setVideoEnhancementProfile(profile)
        setVideoUpscalingEnabled(settings.videoEnhancementUpscaling)
        setVideoNoiseReductionEnabled(settings.videoEnhancementDenoise)
        setVideoVibranceEnabled(settings.videoEnhancementVibrance)
        if (settings.videoEnhancementCustom) {
            setCustomVideoEnhancement(
                customMode = true,
                denoiseStrength = settings.videoEnhancementDenoiseStrength,
                detailStrength = settings.videoEnhancementDetailStrength,
                contrastBoost = settings.videoEnhancementContrastBoost,
                vibranceStrength = settings.videoEnhancementVibranceStrength
            )
        }
    }

    /**
     * Atomically switch the internal GPU detail and denoise stages. This avoids
     * two separate Media3 effect-graph rebuilds when Google AI falls back to GPU.
     */
    fun setInternalGpuEnhancementEnabled(
        enabled: Boolean,
        upscale: Boolean = true,
        denoise: Boolean = true,
        vibrance: Boolean = true,
        onResult: (Boolean) -> Unit = {}
    ) {
        val player = _controller.value ?: run {
            onResult(false)
            return
        }
        val command = androidx.media3.session.SessionCommand(
            PlaybackVideoEffects.ACTION_INTERNAL_GPU_ENHANCEMENT,
            Bundle.EMPTY
        )
        val args = Bundle().apply {
            putBoolean(PlaybackVideoEffects.KEY_ENABLED, enabled)
            putBoolean(PlaybackVideoEffects.KEY_REQUEST_UPSCALING, upscale)
            putBoolean(PlaybackVideoEffects.KEY_REQUEST_DENOISE, denoise)
            putBoolean(PlaybackVideoEffects.KEY_REQUEST_VIBRANCE, vibrance)
        }
        val future = runCatching { player.sendCustomCommand(command, args) }.getOrNull() ?: run {
            onResult(false)
            return
        }
        future.addListener(
            {
                val result = runCatching { future.get() }.getOrNull()
                val success = result?.resultCode == SessionResult.RESULT_SUCCESS
                if (success) {
                    val state = result.extras
                    _videoUpscalingEnabled.value =
                        state.getBoolean(PlaybackVideoEffects.KEY_STATE_UPSCALING, enabled)
                    _videoNoiseReductionEnabled.value =
                        state.getBoolean(PlaybackVideoEffects.KEY_STATE_NOISE_REDUCTION, enabled)
                    _videoVibranceEnabled.value =
                        state.getBoolean(PlaybackVideoEffects.KEY_STATE_VIBRANCE, enabled && vibrance)
                    publishVideoEffectStateFromCommand(state)
                } else {
                    _videoUpscalingError.value =
                        app.getString(com.malekplay.R.string.player_video_effect_unavailable)
                }
                onResult(success)
            },
            ContextCompat.getMainExecutor(app)
        )
    }


    /** Applies a requested quality preset; the service may cap it for device safety. */
    fun setVideoEnhancementProfile(profile: VideoEnhancementProfile) {
        val player = _controller.value ?: return
        _videoUpscalingError.value = null
        val command = androidx.media3.session.SessionCommand(
            PlaybackVideoEffects.ACTION_QUALITY_PROFILE, Bundle.EMPTY
        )
        val args = Bundle().apply {
            putString(PlaybackVideoEffects.KEY_PROFILE, profile.wireValue)
        }
        val future = runCatching { player.sendCustomCommand(command, args) }.getOrNull() ?: run {
            _videoUpscalingError.value = app.getString(com.malekplay.R.string.player_video_effect_unavailable)
            return
        }
        future.addListener(
            {
                val result = runCatching { future.get() }.getOrNull()
                val success = result?.resultCode == SessionResult.RESULT_SUCCESS
                if (success) _videoEnhancementProfile.value = profile
                else _videoUpscalingError.value = app.getString(com.malekplay.R.string.player_video_effect_unavailable)
                publishVideoEffectStateFromCommand(result?.extras)
                if (!success) refreshVideoEffectState()
            },
            ContextCompat.getMainExecutor(app)
        )
    }

    private fun setVideoEffectEnabled(
        action: String,
        enabled: Boolean,
        publishState: (Boolean) -> Unit
    ) {
        val player = _controller.value ?: return
        _videoUpscalingError.value = null
        val command = androidx.media3.session.SessionCommand(action, Bundle.EMPTY)
        val args = Bundle().apply { putBoolean(PlaybackVideoEffects.KEY_ENABLED, enabled) }
        val future = runCatching { player.sendCustomCommand(command, args) }.getOrNull() ?: run {
            publishState(false)
            _videoUpscalingError.value = app.getString(com.malekplay.R.string.player_video_effect_unavailable)
            return
        }
        future.addListener(
            {
                val result = runCatching { future.get() }.getOrNull()
                val success = result?.resultCode == SessionResult.RESULT_SUCCESS
                publishState(enabled && success)
                publishVideoEffectStateFromCommand(result?.extras)
                if (!success) {
                    _videoUpscalingError.value = app.getString(com.malekplay.R.string.player_video_effect_unavailable)
                }
            },
            ContextCompat.getMainExecutor(app)
        )
    }

    fun clearVideoUpscalingError() {
        _videoUpscalingError.value = null
    }

    fun clearGpuRecoveryMessage() {
        _gpuRecoveryMessage.value = null
    }

    // ------------------------------------------------------------ playback

    /**
     * Replaces the queue and starts playback.
     * `startPositionMs` is ignored when the caller passes -1 and resume is enabled.
     */
    fun playQueue(
        items: List<DomainMedia>,
        startIndex: Int = 0,
        startPositionMs: Long = 0L,
        speed: Float = 1f,
        shuffle: Boolean = false
    ) {
        if (_dlnaPlayback.value.activeDevice != null) {
            stopDlnaPlayback {
                playQueue(items, startIndex, startPositionMs, speed, shuffle)
            }
            return
        }
        val player = _controller.value ?: return
        if (items.isEmpty()) return
        val requestedIndex = startIndex.coerceIn(0, items.lastIndex)
        val requestedMediaId = items[requestedIndex].id
        // Enforce the parent allowlist at the playback boundary, not only in UI lists.
        val safeItems = if (parentalControl.isEnabled) {
            val approvedIds = parentalControl.allowedMediaIds
            items.filter { it.id in approvedIds }
        } else items
        val safeIndex = safeItems.indexOfFirst { it.id == requestedMediaId }
        if (safeIndex < 0) {
            _playerError.value = app.getString(com.malekplay.R.string.error_kids_content_not_approved)
            return
        }
        _queue.value = safeItems
        _currentIndex.value = safeIndex
        _queueSize.value = safeItems.size
        val nextMediaId = safeItems[safeIndex].id
        clearSubtitleTranslationSource()
        if (nextMediaId != currentMediaId) clearOnlineSubtitleState()
        restoredTrackPreferenceIds.remove(nextMediaId)
        currentMediaId = nextMediaId
        _currentItemId.value = nextMediaId
        _playerError.value = null

        // Do not scan every item in the folder before playback starts. Large folders
        // can contain hundreds of videos and sidecar subtitle lookups used to delay
        // the first frame. Resolve only the selected video's companion subtitle.
        // Other queue items are handed to ExoPlayer immediately without blocking startup.
        val requestGeneration = ++playbackGeneration
        viewModelScope.launch {
            val selectedMedia = safeItems[safeIndex]
            val selectedSubtitle = withContext(Dispatchers.IO) {
                if (selectedMedia.isVideo) {
                    LocalSubtitleResolver.findMatchingSubtitle(app, selectedMedia)
                } else null
            }
            if (requestGeneration != playbackGeneration || _controller.value !== player) return@launch
            if (selectedSubtitle != null && SubtitleQueryCleaner.normalizeLanguage(selectedSubtitle.language) != "ar") {
                translationSourceSubtitleUri = selectedSubtitle.uri
                _subtitleTranslationAvailable.value = true
                _subtitleTranslationError.value = null
            }
            val mediaItems = safeItems.mapIndexed { index, media ->
                if (index == safeIndex) media.toMedia3Item(selectedSubtitle)
                else media.toMedia3Item(null)
            }
            player.setMediaItems(
                mediaItems,
                safeIndex,
                startPositionMs.coerceAtLeast(0L)
            )
            player.shuffleModeEnabled = shuffle
            player.setPlaybackSpeed(PlaybackValuePolicy.normalizeSpeed(speed))
            player.prepare()
            player.playWhenReady = true
            refreshStats()
            if (WebCastRegistry.state.value.running) syncWebCastQueue()
        }
    }

    /** Convenience wrapper for the common "open this one file" case. */
    fun playSingle(item: DomainMedia, startPositionMs: Long = 0L, speed: Float = 1f) =
        playQueue(listOf(item), 0, startPositionMs, speed)

    /**
     * Plays a Uri that has no library row — a file opened from another app or a
     * network stream. The Uri doubles as the media id so progress still sticks.
     */
    fun playExternalUri(uri: Uri, startPositionMs: Long = 0L, speed: Float = 1f) {
        if (_dlnaPlayback.value.activeDevice != null) {
            stopDlnaPlayback {
                playExternalUri(uri, startPositionMs, speed)
            }
            return
        }
        playbackGeneration++
        if (parentalControl.isEnabled) {
            _playerError.value = app.getString(com.malekplay.R.string.error_kids_parent_approval_only)
            return
        }
        val player = _controller.value ?: return
        _queue.value = emptyList()
        val nextMediaId = uri.toString()
        clearSubtitleTranslationSource()
        if (nextMediaId != currentMediaId) clearOnlineSubtitleState()
        currentMediaId = nextMediaId
        _currentItemId.value = nextMediaId
        _playerError.value = null
        val requestGeneration = playbackGeneration
        viewModelScope.launch {
            val providerMime = withContext(Dispatchers.IO) {
                if (uri.scheme.equals("content", ignoreCase = true)) {
                    runCatching { app.contentResolver.getType(uri) }.getOrNull()
                } else null
            }
            if (requestGeneration != playbackGeneration || _controller.value !== player) return@launch
            player.setMediaItem(mediaItemFromUri(uri, providerMimeType = providerMime))
            player.seekTo(startPositionMs.coerceAtLeast(0L))
            player.setPlaybackSpeed(PlaybackValuePolicy.normalizeSpeed(speed))
            player.prepare()
            player.playWhenReady = true
            refreshStats()
            if (WebCastRegistry.state.value.running) syncWebCastQueue()
        }
    }

    /**
     * Starts remote playback for the current Media3 item. The existing local
     * player is paused only after the renderer accepts the Play command.
     */
    fun startDlnaPlayback(device: DiscoveredNetworkDevice, title: String) {
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                val player = _controller.value
                val item = player?.currentMediaItem
                if (player == null || item == null) {
                    publishDlnaError(app.getString(com.malekplay.R.string.error_player_not_ready))
                    return@withLock
                }
                val previous = _dlnaPlayback.value.activeDevice
                var previousStopped = previous == null || previous.id == device.id
                try {
                    if (previous != null && previous.id != device.id) {
                        dlnaPlaybackController.stop(previous)
                        previousStopped = true
                        dlnaPollingJob?.cancel()
                        dlnaPollingJob = null
                        dlnaSessionGeneration++
                        publishDlnaSelection(DlnaPlaybackState())
                    }
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(isConnecting = true, errorMessage = null)
                    dlnaPlaybackController.play(
                        device = device,
                        mediaItem = item,
                        title = title,
                        subtitleOverrideUri = translationSourceSubtitleUri
                    )
                    player.pause()
                    val initialVolume = runCatching { dlnaPlaybackController.getVolume(device) }.getOrNull()
                    val initialMute = runCatching { dlnaPlaybackController.getMute(device) }.getOrNull() ?: false
                    val caps = runCatching { dlnaPlaybackController.inspectCapabilities(device) }
                        .getOrElse { dlnaPlaybackController.capabilitiesFor(device) }
                    publishDlnaSelection(DlnaPlaybackState(
                        activeDevice = device,
                        isPlaying = true,
                        isConnecting = false,
                        isConnected = true,
                        volumePercent = initialVolume,
                        isMuted = initialMute,
                        capabilities = caps
                    ))
                    startDlnaPolling(device)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val previousStillActive = previous?.takeIf {
                        it.id == device.id || !previousStopped
                    }
                    publishDlnaSelection(DlnaPlaybackState(
                        activeDevice = previousStillActive,
                        isConnected = previousStillActive != null,
                        errorMessage = error.message?.takeIf { it.isNotBlank() }
                            ?: app.getString(com.malekplay.R.string.error_dlna_cast_failed)
                    ))
                }
            }
        }
    }

    fun toggleDlnaPlayback() {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                val state = _dlnaPlayback.value
                if (state.activeDevice?.id != requested.id) return@withLock
                try {
                    if (state.isPlaying) dlnaPlaybackController.pause(requested)
                    else dlnaPlaybackController.resume(requested)
                    _dlnaPlayback.value = state.copy(isPlaying = !state.isPlaying, errorMessage = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    publishDlnaCommandFailure(error, app.getString(com.malekplay.R.string.error_dlna_control_failed))
                }
            }
        }
    }

    fun seekDlnaTo(positionMs: Long) {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        val target = positionMs.coerceAtLeast(0L).let { value ->
            _dlnaPlayback.value.durationMs.takeIf { it > 0L }?.let { value.coerceAtMost(it) } ?: value
        }
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                if (_dlnaPlayback.value.activeDevice?.id != requested.id) return@withLock
                try {
                    dlnaPlaybackController.seek(requested, target)
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(positionMs = target, errorMessage = null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        capabilities = dlnaPlaybackController.capabilitiesFor(requested)
                    )
                    publishDlnaCommandFailure(error, app.getString(com.malekplay.R.string.error_dlna_seek_failed))
                }
            }
        }
    }

    fun seekDlnaBy(deltaMs: Long) {
        seekDlnaByWithFeedback(deltaMs) {}
    }

    fun seekDlnaByWithFeedback(deltaMs: Long, onApplied: (Long) -> Unit) {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                val state = _dlnaPlayback.value
                if (state.activeDevice?.id != requested.id) return@withLock
                val target = PlaybackValuePolicy.addSeekDelta(state.positionMs, deltaMs)
                    .coerceAtMost(state.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
                try {
                    dlnaPlaybackController.seek(requested, target)
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(positionMs = target, errorMessage = null)
                    onApplied(target - state.positionMs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        capabilities = dlnaPlaybackController.capabilitiesFor(requested)
                    )
                    publishDlnaCommandFailure(error, app.getString(com.malekplay.R.string.error_dlna_seek_failed))
                }
            }
        }
    }

    fun stepDlnaVolume(up: Boolean) {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                if (_dlnaPlayback.value.activeDevice?.id != requested.id) return@withLock
                runCatching {
                    dlnaPlaybackController.stepVolume(requested, up)
                    val refreshed = dlnaPlaybackController.getVolume(requested)
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        volumePercent = refreshed ?: _dlnaPlayback.value.volumePercent,
                        isMuted = false,
                        errorMessage = null
                    )
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        capabilities = dlnaPlaybackController.capabilitiesFor(requested)
                    )
                    publishDlnaError(err.message ?: app.getString(com.malekplay.R.string.error_dlna_volume_unsupported))
                }
            }
        }
    }

    fun toggleDlnaMute() {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                val state = _dlnaPlayback.value
                if (state.activeDevice?.id != requested.id) return@withLock
                val nextMuted = !state.isMuted
                runCatching {
                    dlnaPlaybackController.setMute(requested, nextMuted)
                    _dlnaPlayback.value = state.copy(isMuted = nextMuted, errorMessage = null)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        capabilities = dlnaPlaybackController.capabilitiesFor(requested)
                    )
                    publishDlnaError(err.message ?: app.getString(com.malekplay.R.string.error_dlna_mute_unsupported))
                }
            }
        }
    }

    fun startWebCast(requirePin: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                WebCastRegistry.start(app, requirePin)
            }.onSuccess {
                withContext(Dispatchers.Main.immediate) {
                    syncWebCastQueue()
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                publishDlnaError(err.message ?: app.getString(com.malekplay.R.string.error_dlna_webcast_failed))
            }
        }
    }

    fun stopWebCast() {
        WebCastRegistry.stop()
    }

    fun setWebCastRequirePin(requirePin: Boolean) {
        WebCastRegistry.setRequirePin(requirePin)
    }

    fun regenerateWebCastPin() {
        WebCastRegistry.regeneratePin()
    }

    fun syncWebCastQueue() {
        val player = _controller.value
        val items = _queue.value
        val castItems: List<WebCastItem> = if (items.isNotEmpty()) {
            items.mapIndexed { idx, media ->
                val activeSub = if (idx == _currentIndex.value) {
                    player?.currentMediaItem?.localConfiguration?.subtitleConfigurations?.lastOrNull()?.uri
                        ?: translationSourceSubtitleUri
                } else null
                WebCastItem(
                    id = "item-$idx-${media.id.hashCode().toUInt()}",
                    title = media.displayTitle.ifBlank { media.title },
                    uri = media.uri,
                    mimeType = media.mimeType,
                    durationMs = media.durationMs,
                    subtitleUri = activeSub,
                    subtitleTitle = media.title
                )
            }
        } else {
            val current = player?.currentMediaItem
            val local = current?.localConfiguration
            if (current != null && local != null) {
                val title = current.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
                    ?: local.uri.lastPathSegment
                    ?: "MalekPlay Stream"
                val mime = local.mimeType ?: app.contentResolver.getType(local.uri) ?: "video/mp4"
                listOf(
                    WebCastItem(
                        id = "single-${current.mediaId.hashCode().toUInt()}",
                        title = title,
                        uri = local.uri,
                        mimeType = mime,
                        durationMs = player.duration.coerceAtLeast(0L),
                        subtitleUri = local.subtitleConfigurations.lastOrNull()?.uri
                            ?: translationSourceSubtitleUri,
                        subtitleTitle = title
                    )
                )
            } else emptyList()
        }
        val activeIdx = _currentIndex.value.coerceIn(0, (castItems.size - 1).coerceAtLeast(0))
        WebCastRegistry.updateQueue(castItems, activeIdx)
        if (player != null) {
            WebCastRegistry.updatePlaybackSnapshot(
                activeIndex = activeIdx,
                positionMs = player.currentPosition,
                durationMs = player.duration.coerceAtLeast(0L),
                isPlaying = player.isPlaying
            )
        }
    }

    /**
     * Stops the remote session. When resumeLocal is true, playback returns to
     * the phone at the last confirmed remote position.
     */
    fun stopDlnaPlayback(
        resumeLocal: Boolean = false,
        onStopped: (() -> Unit)? = null
    ) {
        val requested = _dlnaPlayback.value.activeDevice ?: return
        val resumePosition = _dlnaPlayback.value.positionMs
        dlnaPollingJob?.cancel()
        dlnaPollingJob = null
        dlnaSessionGeneration++
        viewModelScope.launch {
            dlnaCommandMutex.withLock {
                if (_dlnaPlayback.value.activeDevice?.id != requested.id) return@withLock
                var stopFailure: Exception? = null
                try {
                    dlnaPlaybackController.stop(requested)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    stopFailure = error
                }

                if (stopFailure == null) {
                    if (resumeLocal) {
                        _controller.value?.let { local ->
                            local.seekTo(resumePosition)
                            local.play()
                        }
                    }
                    publishDlnaSelection(DlnaPlaybackState())
                    onStopped?.invoke()
                } else {
                    // Keep the device identity so the user can retry stopping it;
                    // never start local playback while the remote stop is unconfirmed.
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        isConnected = false,
                        errorMessage = stopFailure.message?.takeIf { it.isNotBlank() }
                            ?: app.getString(com.malekplay.R.string.error_dlna_stop_unconfirmed)
                    )
                    startDlnaPolling(requested)
                }
            }
        }
    }

    fun clearDlnaError() {
        _dlnaPlayback.value = _dlnaPlayback.value.copy(errorMessage = null)
    }

    private fun publishDlnaSelection(state: DlnaPlaybackState) {
        dlnaDeviceAnnouncements.select(state.activeDevice?.id)
        _dlnaPlayback.value = state
    }

    fun consumeDlnaDeviceAnnouncement(deviceId: String): Boolean =
        _dlnaPlayback.value.activeDevice?.id == deviceId && dlnaDeviceAnnouncements.consume(deviceId)

    private fun startDlnaPolling(device: DiscoveredNetworkDevice) {
        dlnaPollingJob?.cancel()
        val generation = ++dlnaSessionGeneration
        dlnaPollingJob = viewModelScope.launch {
            var consecutiveFailures = 0
            while (isActive && generation == dlnaSessionGeneration &&
                _dlnaPlayback.value.activeDevice?.id == device.id
            ) {
                try {
                    val position = dlnaPlaybackController.getPosition(device)
                    if (generation != dlnaSessionGeneration ||
                        _dlnaPlayback.value.activeDevice?.id != device.id
                    ) break
                    consecutiveFailures = 0
                    val remoteState = position?.transportState?.uppercase()
                    val updatedPlaying = when (remoteState) {
                        "PLAYING", "TRANSITIONING" -> true
                        "PAUSED_PLAYBACK", "STOPPED", "NO_MEDIA_PRESENT" -> false
                        else -> _dlnaPlayback.value.isPlaying
                    }
                    _dlnaPlayback.value = _dlnaPlayback.value.copy(
                        positionMs = position?.positionMs ?: _dlnaPlayback.value.positionMs,
                        durationMs = position?.durationMs ?: _dlnaPlayback.value.durationMs,
                        isPlaying = updatedPlaying,
                        isConnected = true,
                        errorMessage = null
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (generation != dlnaSessionGeneration ||
                        _dlnaPlayback.value.activeDevice?.id != device.id
                    ) break
                    consecutiveFailures++
                    if (consecutiveFailures >= DLNA_FAILURES_BEFORE_DISCONNECT) {
                        _dlnaPlayback.value = _dlnaPlayback.value.copy(
                            isConnected = false,
                            errorMessage = app.getString(com.malekplay.R.string.error_dlna_disconnected)
                        )
                    }
                }
                delay(if (consecutiveFailures == 0) DLNA_POLL_INTERVAL_MS else DLNA_RETRY_INTERVAL_MS)
            }
        }
    }

    private fun publishDlnaError(message: String) {
        _dlnaPlayback.value = _dlnaPlayback.value.copy(errorMessage = message)
    }

    private fun publishDlnaCommandFailure(error: Exception, fallback: String) {
        val isUnsupported = error is UnsupportedOperationException
        _dlnaPlayback.value = _dlnaPlayback.value.copy(
            isConnected = if (isUnsupported) _dlnaPlayback.value.isConnected else false,
            errorMessage = error.message?.takeIf { it.isNotBlank() } ?: fallback
        )
    }

    fun togglePlayPause() {
        val player = _controller.value ?: return
        if (player.isPlaying) player.pause() else player.play()
    }

    /** Clears any previously playing item before entering the restricted kids experience. */
    fun stopForParentalMode() {
        if (_dlnaPlayback.value.activeDevice != null) stopDlnaPlayback()
        playbackGeneration++
        val player = _controller.value ?: return
        player.playWhenReady = false
        player.stop()
        player.clearMediaItems()
        _queue.value = emptyList()
        _currentIndex.value = 0
        _queueSize.value = 0
        currentMediaId = null
        _currentItemId.value = null
        _playerError.value = null
    }

    fun seekTo(positionMs: Long) {
        val player = _controller.value ?: return
        val target = positionMs.coerceIn(0L, player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE)
        player.seekTo(target)
        _positionMs.value = target
    }

    fun seekBy(deltaMs: Long) {
        val player = _controller.value ?: return
        seekTo(PlaybackValuePolicy.addSeekDelta(player.currentPosition, deltaMs))
    }

    fun seekByWithFeedback(deltaMs: Long): Long {
        val player = _controller.value ?: return 0L
        val applied = com.malekplay.player.seekWithFeedback(player, deltaMs)
        _positionMs.value = player.currentPosition
        return applied
    }

    fun seekToNext() = moveToAdjacentItem(forward = true)

    fun seekToPrevious() = moveToAdjacentItem(forward = false)

    /**
     * Moves to the adjacent media item, deliberately.
     *
     * `Player.seekToPrevious()` is not "previous video": Media3 restarts the
     * current item when the position is past `maxSeekToPreviousPosition`, and
     * `seekToNext()` silently does nothing at the end of the queue or while
     * repeat-one is active. Both made the buttons look broken, so navigation is
     * done with the explicit media-item calls and every rejected request gets
     * an explanation instead of an enabled no-op.
     *
     * The explanations are resources, not Kotlin literals: the app ships an
     * Arabic and an English locale, and a hard-coded Arabic sentence would have
     * been shown verbatim to English users.
     */
    private fun moveToAdjacentItem(forward: Boolean) {
        val player = _controller.value ?: run {
            _queueNavigationMessage.value = app.getString(com.malekplay.R.string.player_queue_not_ready)
            return
        }
        val itemCount = player.mediaItemCount
        val commandAvailable = if (forward) {
            player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        } else {
            player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        val status = if (forward) {
            PlayerQueueNavigationPolicy.decideNext(
                itemCount = itemCount,
                hasNextMediaItem = player.hasNextMediaItem(),
                canSeekToNextMediaItem = commandAvailable
            )
        } else {
            PlayerQueueNavigationPolicy.decidePrevious(
                itemCount = itemCount,
                hasPreviousMediaItem = player.hasPreviousMediaItem(),
                canSeekToPreviousMediaItem = commandAvailable
            )
        }
        when (status) {
            PlayerQueueNavigationPolicy.Status.MOVE -> {
                _queueNavigationMessage.value = null
                if (forward) player.seekToNextMediaItem() else player.seekToPreviousMediaItem()
                publishQueueNavigationAvailability(player)
            }
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_EMPTY ->
                _queueNavigationMessage.value = app.getString(com.malekplay.R.string.player_queue_empty)
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_NO_NEXT ->
                _queueNavigationMessage.value = app.getString(com.malekplay.R.string.player_queue_no_next)
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_NO_PREVIOUS ->
                _queueNavigationMessage.value = app.getString(com.malekplay.R.string.player_queue_no_previous)
            PlayerQueueNavigationPolicy.Status.UNAVAILABLE_COMMAND ->
                _queueNavigationMessage.value = app.getString(com.malekplay.R.string.player_queue_not_ready)
        }
    }

    fun clearQueueNavigationMessage() {
        _queueNavigationMessage.value = null
    }

    private fun refreshQueueNavigationAvailability() {
        _controller.value?.let(::publishQueueNavigationAvailability)
            ?: run {
                _canSeekToNextItem.value = false
                _canSeekToPreviousItem.value = false
            }
    }

    /**
     * Refreshes the two button states from the live player. Called on every
     * event that can change them: queue transitions, timeline changes and the
     * moment a controller first connects.
     */
    private fun publishQueueNavigationAvailability(player: Player) {
        val itemCount = player.mediaItemCount
        _canSeekToNextItem.value = PlayerQueueNavigationPolicy.canMoveNext(
            itemCount = itemCount,
            hasNextMediaItem = player.hasNextMediaItem(),
            commandAvailable = player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        )
        _canSeekToPreviousItem.value = PlayerQueueNavigationPolicy.canMovePrevious(
            itemCount = itemCount,
            hasPreviousMediaItem = player.hasPreviousMediaItem(),
            commandAvailable = player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        )
    }

    fun setSpeed(value: Float) {
        val safeSpeed = PlaybackValuePolicy.normalizeSpeed(value)
        _controller.value?.setPlaybackSpeed(safeSpeed)
        _speed.value = safeSpeed
    }

    fun cycleRepeatMode() {
        val player = _controller.value ?: return
        val next = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        player.repeatMode = next
        _repeatMode.value = next
    }

    fun toggleShuffle() {
        val player = _controller.value ?: return
        player.shuffleModeEnabled = !player.shuffleModeEnabled
        _shuffleEnabled.value = player.shuffleModeEnabled
    }

    /** Stops active playback and clears the mini-player dock cleanly. */
    fun dismissMiniPlayer() {
        if (_dlnaPlayback.value.activeDevice != null) stopDlnaPlayback()
        playbackGeneration++
        val player = _controller.value ?: return
        player.playWhenReady = false
        player.stop()
        player.clearMediaItems()
        _queue.value = emptyList()
        _currentIndex.value = 0
        _queueSize.value = 0
        _isPlaying.value = false
        _positionMs.value = 0L
        _durationMs.value = 0L
        currentMediaId = null
        _currentItemId.value = null
    }

    /** Adds an external subtitle without discarding the current playback queue. */
    fun addExternalSubtitle(
        uri: Uri,
        rememberAsTranslationSource: Boolean = true,
        language: String = "und",
        label: String? = null
    ) {
        val targetMediaId = currentMediaId
        viewModelScope.launch {
            addExternalSubtitleForMedia(
                uri = uri,
                targetMediaId = targetMediaId,
                rememberAsTranslationSource = rememberAsTranslationSource,
                subtitleLanguage = language,
                subtitleLabel = label
            )
        }
    }

    private suspend fun awaitConnectedController(timeoutMs: Long = 5_000L): MediaController? {
        _controller.value?.let { return it }
        connect()
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            _controller.first { it != null }
        }
    }

    /**
     * Attaches a subtitle to the exact media item that initiated the operation.
     * This is suspendable so download/translation callers can report success only
     * after Media3 has actually received the updated item.
     */
    private suspend fun addExternalSubtitleForMedia(
        uri: Uri,
        targetMediaId: String?,
        rememberAsTranslationSource: Boolean,
        subtitleLanguage: String = "und",
        subtitleLabel: String? = null
    ): Boolean {
        val extension = try {
            withContext(Dispatchers.IO) { resolveSubtitleExtension(uri) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            SubtitleErrorMapper.logFailure(SubtitlePipelineStage.PARSING, error, detail = "resolveSubtitleExtension")
            _playerError.value = SubtitleErrorMapper.toUserMessage(app, SubtitlePipelineStage.PARSING, error)
            return false
        }
        val mimeType = when (extension) {
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "vtt" -> MimeTypes.TEXT_VTT
            else -> null
        }
        if (mimeType == null) {
            _playerError.value =
                app.getString(com.malekplay.R.string.subtitle_unsupported_format)
            return false
        }
        val player = awaitConnectedController() ?: run {
            _playerError.value =
                app.getString(com.malekplay.R.string.subtitle_player_not_ready)
            return false
        }
        val effectiveTargetId = targetMediaId ?: player.currentMediaItem?.mediaId
        if (effectiveTargetId == null) {
            _playerError.value =
                app.getString(com.malekplay.R.string.subtitle_no_active_video)
            return false
        }
        if (currentMediaId != null && effectiveTargetId != currentMediaId) {
            _playerError.value =
                app.getString(com.malekplay.R.string.subtitle_video_changed_attach)
            return false
        }
        val index = player.currentMediaItemIndex
        val current = player.currentMediaItem
        if (current == null || index !in 0 until player.mediaItemCount ||
            (current.mediaId.isNotBlank() && current.mediaId != effectiveTargetId)
        ) {
            _playerError.value =
                app.getString(com.malekplay.R.string.subtitle_no_active_video)
            return false
        }
        if (rememberAsTranslationSource) {
            translationSourceSubtitleUri = uri
            _subtitleTranslationAvailable.value = true
            _subtitleTranslationError.value = null
        }
        val existing = current.localConfiguration?.subtitleConfigurations.orEmpty()
        val subtitleId = "malekplay_ext:${uri}"
        val cleanLanguage = subtitleLanguage.trim().ifBlank { "und" }
        val cleanLabel = subtitleLabel?.trim()?.takeIf { it.isNotBlank() }

        // Prevent old saved subtitle preferences from overriding the newly selected track.
        restoredTrackPreferenceIds.add(effectiveTargetId)
        pendingExternalSubtitleMediaId = effectiveTargetId
        pendingExternalSubtitleId = subtitleId
        pendingExternalSubtitleLabel = cleanLabel

        val existingConfig = existing.firstOrNull { it.uri == uri }
        if (existingConfig != null) {
            val existingMatchId = existingConfig.id ?: subtitleId
            pendingExternalSubtitleId = existingMatchId
            val matchedGroup = lastGroups.firstOrNull { group ->
                group.type == C.TRACK_TYPE_TEXT &&
                    (0 until group.length).any { idx ->
                        val fmt = group.getTrackFormat(idx)
                        val fid = fmt.id
                        fid == existingMatchId || fid?.endsWith(":$existingMatchId") == true ||
                            (cleanLabel != null && fmt.label == cleanLabel)
                    }
            }
            val builder = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            if (matchedGroup != null) {
                val trackIndex = (0 until matchedGroup.length).first { idx ->
                    val fmt = matchedGroup.getTrackFormat(idx)
                    val fid = fmt.id
                    fid == existingMatchId || fid?.endsWith(":$existingMatchId") == true ||
                        (cleanLabel != null && fmt.label == cleanLabel)
                }
                builder.setOverrideForType(TrackSelectionOverride(matchedGroup.mediaTrackGroup, trackIndex))
            } else {
                builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
            }
            player.trackSelectionParameters = builder.build()
            _textTrackDisabled.value = false
            refreshTracks()
            _playerError.value = null
            if (WebCastRegistry.state.value.running) syncWebCastQueue()
            return true
        }

        // Clear SELECTION_FLAG_DEFAULT on prior external subtitle configurations so Media3's
        // DefaultTrackSelector and AssHandler unambiguously activate the newly attached subtitle.
        val demotedExisting = existing.map { prior ->
            if ((prior.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) {
                prior.buildUpon()
                    .setSelectionFlags(prior.selectionFlags and C.SELECTION_FLAG_DEFAULT.inv())
                    .build()
            } else {
                prior
            }
        }
        val configuration = MediaItem.SubtitleConfiguration.Builder(uri)
            .setId(subtitleId)
            .setMimeType(mimeType)
            .setLanguage(cleanLanguage)
            .apply { if (cleanLabel != null) setLabel(cleanLabel) }
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val updated = current.buildUpon()
            .setSubtitleConfigurations(demotedExisting + configuration)
            .build()
        val position = player.currentPosition.coerceAtLeast(0L)
        val playWhenReady = player.playWhenReady
        return try {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
            _textTrackDisabled.value = false
            val itemCount = player.mediaItemCount
            if (itemCount > 25) {
                // Avoid sending hundreds/thousands of MediaItems over Binder IPC (TransactionTooLargeException).
                player.replaceMediaItem(index, updated)
                player.seekTo(index, position)
            } else {
                val queue = (0 until itemCount).map { itemIndex ->
                    if (itemIndex == index) updated else player.getMediaItemAt(itemIndex)
                }
                try {
                    player.setMediaItems(queue, index, position)
                } catch (ipcFailure: Throwable) {
                    if (ipcFailure is CancellationException) throw ipcFailure
                    Log.w("PlayerViewModel", "Falling back to replaceMediaItem for external subtitle", ipcFailure)
                    player.replaceMediaItem(index, updated)
                    player.seekTo(index, position)
                }
            }
            if (player.playbackState == Player.STATE_IDLE) {
                player.prepare()
            } else {
                player.prepare()
            }
            player.playWhenReady = playWhenReady
            _playerError.value = null
            if (WebCastRegistry.state.value.running) syncWebCastQueue()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            SubtitleErrorMapper.logFailure(SubtitlePipelineStage.PLAYER_BINDING, error, detail = "addExternalSubtitleForMedia")
            _playerError.value = SubtitleErrorMapper.toUserMessage(app, SubtitlePipelineStage.PLAYER_BINDING, error)
            false
        }
    }

    /** Resolves provider URIs using display name, MIME type, then a bounded content sniff. */
    private fun resolveSubtitleExtension(uri: Uri): String? {
        val supported = setOf("ass", "ssa", "srt", "vtt")
        // Prefer a strong content signature so providers that expose a misleading
        // display name or generic MIME type do not attach the wrong Media3 decoder.
        val prefix = runCatching {
            app.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = ByteArray(32_768)
                var offset = 0
                while (offset < bytes.size) {
                    val read = input.read(bytes, offset, bytes.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset > 0) {
                    runCatching { SrtSubtitleParser.decode(bytes.copyOf(offset)) }
                        .getOrElse { String(bytes, 0, offset, Charsets.UTF_8) }
                } else ""
            }
        }.getOrNull().orEmpty()
        SrtSubtitleParser.detectFormat(prefix)?.let { return it }

        val displayName = runCatching {
            app.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column >= 0) cursor.getString(column) else null
                } else null
            }
        }.getOrNull()
        val nameExtension = displayName.orEmpty().substringAfterLast('.', "")
            .lowercase(java.util.Locale.ROOT).takeIf { it in supported }
            ?: uri.lastPathSegment.orEmpty().substringAfterLast('.', "")
                .lowercase(java.util.Locale.ROOT).takeIf { it in supported }
        if (nameExtension != null) return nameExtension

        return when (runCatching { app.contentResolver.getType(uri) }.getOrNull()
            ?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)) {
            "text/vtt" -> "vtt"
            "application/x-subrip", "application/srt", "text/srt" -> "srt"
            "text/x-ssa", "application/x-ass", "text/x-ass" -> "ass"
            else -> null
        }
    }

    private fun clearSubtitleTranslationSource() {
        cancelSubtitleTranslation()
        translationSourceSubtitleUri = null
        pendingExternalSubtitleMediaId = null
        pendingExternalSubtitleId = null
        pendingExternalSubtitleLabel = null
        _subtitleTranslationAvailable.value = false
        _subtitleTranslationError.value = null
        _subtitleTranslationCompletedCues.value = 0
        _subtitleTranslationTotalCues.value = 0
    }

    private fun clearOnlineSubtitleState() {
        onlineSubtitleDownload.cancel()
        onlineSubtitleSearchGeneration++
        onlineSubtitleSearchJob?.cancel()
        onlineSubtitleSearchJob = null
        _onlineSubtitleLoading.value = false
        _onlineSubtitleResults.value = emptyList()
        _onlineSubtitleError.value = null
        clearOnlineSubtitlePreview()
        clearOnlineSubtitleEpisodeGuide()
    }

    /** Translates the currently added external subtitle to Arabic on-device. */
    fun translateCurrentSubtitleToArabic(sourceLanguageCode: String = "en") {
        val source = translationSourceSubtitleUri ?: run {
            _subtitleTranslationError.value =
                app.getString(com.malekplay.R.string.subtitle_add_external_first)
            return
        }
        if (_subtitleTranslationLoading.value) return
        val targetMediaId = currentMediaId ?: run {
            _subtitleTranslationError.value =
                app.getString(com.malekplay.R.string.subtitle_no_active_file)
            return
        }
        val generation = ++subtitleTranslationGeneration
        subtitleTranslationJob = viewModelScope.launch {
            _subtitleTranslationLoading.value = true
            _subtitleTranslationError.value = null
            _subtitleTranslationCompletedCues.value = 0
            _subtitleTranslationTotalCues.value = 0
            try {
                val translated = withContext(Dispatchers.IO) {
                    subtitleTranslationEngine.translateSrtToArabic(
                        source,
                        sourceLanguageCode
                    ) { completed, total ->
                        _subtitleTranslationCompletedCues.value = completed
                        _subtitleTranslationTotalCues.value = total
                    }
                }
                // Translation can take several seconds. Never attach its result
                // to a different item if the viewer changed the queue meanwhile.
                if (currentMediaId != targetMediaId) {
                    _subtitleTranslationError.value =
                        app.getString(com.malekplay.R.string.subtitle_file_changed_translate)
                    return@launch
                }
                if (!addExternalSubtitleForMedia(
                        uri = translated,
                        targetMediaId = targetMediaId,
                        rememberAsTranslationSource = false,
                        subtitleLanguage = "ar",
                        subtitleLabel = app.getString(com.malekplay.R.string.subtitle_translated_arabic_label)
                    )) {
                    _subtitleTranslationError.value = SubtitleErrorMapper.sanitizeCandidateText(_playerError.value)
                        ?: app.getString(com.malekplay.R.string.subtitle_attach_failed)
                    return@launch
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                SubtitleErrorMapper.logFailure(SubtitlePipelineStage.TRANSLATION, error, detail = "translateCurrentSubtitleToArabic")
                currentCoroutineContext().ensureActive()
                _subtitleTranslationError.value = SubtitleErrorMapper.toUserMessage(
                    context = app,
                    stage = SubtitlePipelineStage.TRANSLATION,
                    error = error
                )
            } finally {
                if (generation == subtitleTranslationGeneration) {
                    _subtitleTranslationLoading.value = false
                    subtitleTranslationJob = null
                }
            }
        }
    }

    fun cancelSubtitleTranslation() {
        if (_subtitleTranslationLoading.value) onlineSubtitleDownload.cancel()
        subtitleTranslationGeneration++
        subtitleTranslationJob?.cancel()
        subtitleTranslationJob = null
        _subtitleTranslationLoading.value = false
        _onlineSubtitleLoading.value = false
        _subtitleTranslationCompletedCues.value = 0
        _subtitleTranslationTotalCues.value = 0
        _subtitleTranslationError.value = null
    }

    // --------------------------------------------------------------- tracks

    private fun refreshTracks(tracks: Tracks? = null) {
        val player = _controller.value ?: return
        val current = tracks ?: player.currentTracks
        lastGroups = current.groups
        val audio = mutableListOf<TrackDescriptor>()
        val text = mutableListOf<TrackDescriptor>()
        current.groups.forEachIndexed { groupIndex, group ->
            val type = group.type
            if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) return@forEachIndexed
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val selected = group.isTrackSelected(trackIndex)
                val descriptor = TrackDescriptor(
                    groupIndex = groupIndex,
                    trackIndex = trackIndex,
                    label = buildTrackLabel(format, trackIndex),
                    mimeType = format.sampleMimeType,
                    selected = selected,
                    stableId = stableTrackId(format)
                )
                if (type == C.TRACK_TYPE_AUDIO) audio += descriptor else text += descriptor
            }
        }
        _audioTracks.value = audio
        _textTracks.value = text
        _textTrackDisabled.value = player.trackSelectionParameters.disabledTrackTypes
            .contains(C.TRACK_TYPE_TEXT)

        val pendingId = pendingExternalSubtitleId
        val pendingLabel = pendingExternalSubtitleLabel
        val pendingMedia = pendingExternalSubtitleMediaId
        if (pendingId != null && pendingMedia == currentMediaId) {
            val matchedDescriptor = text.firstOrNull { descriptor ->
                val formatId = lastGroups.getOrNull(descriptor.groupIndex)
                    ?.getTrackFormat(descriptor.trackIndex)
                    ?.id
                formatId == pendingId || formatId?.endsWith(":$pendingId") == true
            } ?: text.lastOrNull { descriptor ->
                val fmt = lastGroups.getOrNull(descriptor.groupIndex)
                    ?.getTrackFormat(descriptor.trackIndex)
                pendingLabel != null && fmt?.label == pendingLabel
            }
            if (matchedDescriptor != null) {
                pendingExternalSubtitleId = null
                pendingExternalSubtitleLabel = null
                pendingExternalSubtitleMediaId = null
                lastGroups.getOrNull(matchedDescriptor.groupIndex)?.let { group ->
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setOverrideForType(
                            TrackSelectionOverride(group.mediaTrackGroup, matchedDescriptor.trackIndex)
                        )
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                    _textTrackDisabled.value = false
                    matchedDescriptor.stableId?.let { stableId ->
                        persistTrackPreferences(
                            subtitleTrackId = stableId,
                            updateSubtitle = true,
                            subtitlesEnabled = true
                        )
                    }
                }
            }
        }
        restoreTrackPreferencesForCurrentMedia()
    }

    /**
     * Restores remembered choices as soon as their matching tracks are exposed.
     * Media3 may publish audio and text groups in separate callbacks, so keep
     * retrying on later track changes instead of permanently consuming the first
     * partial snapshot.
     */
    private fun restoreTrackPreferencesForCurrentMedia() {
        val mediaId = currentMediaId?.takeIf(String::isNotBlank) ?: return
        if (mediaId in restoredTrackPreferenceIds) return
        val cachedPreference = trackPreferencesByMediaId[mediaId]
        if (cachedPreference == null && mediaId in trackPreferencesByMediaId) {
            restoredTrackPreferenceIds.add(mediaId)
            return
        }
        if (!trackPreferenceRestoreInFlight.add(mediaId)) return

        viewModelScope.launch {
            try {
                val preference = cachedPreference ?: runCatchingCancellable {
                    mediaRepository.getTrackPreference(mediaId)
                }.getOrNull().also { trackPreferencesByMediaId[mediaId] = it }
                if (currentMediaId != mediaId) return@launch
                if (preference == null) {
                    restoredTrackPreferenceIds.add(mediaId)
                    return@launch
                }

                val player = _controller.value ?: return@launch
                val audio = _audioTracks.value.firstOrNull {
                    it.stableId != null && it.stableId == preference.audioTrackId
                }
                val subtitle = _textTracks.value.firstOrNull {
                    it.stableId != null && it.stableId == preference.subtitleTrackId
                }
                val builder = player.trackSelectionParameters.buildUpon()
                audio?.let { descriptor ->
                    lastGroups.getOrNull(descriptor.groupIndex)?.let { group ->
                        builder.setOverrideForType(
                            TrackSelectionOverride(group.mediaTrackGroup, descriptor.trackIndex)
                        )
                    }
                }
                subtitle?.let { descriptor ->
                    lastGroups.getOrNull(descriptor.groupIndex)?.let { group ->
                        builder.setOverrideForType(
                            TrackSelectionOverride(group.mediaTrackGroup, descriptor.trackIndex)
                        )
                    }
                }
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !preference.isSubtitleEnabled)
                player.trackSelectionParameters = builder.build()
                _textTrackDisabled.value = !preference.isSubtitleEnabled

                val audioResolved = preference.audioTrackId == null || audio != null
                val subtitleResolved = preference.subtitleTrackId == null || subtitle != null
                if (audioResolved && subtitleResolved) {
                    restoredTrackPreferenceIds.add(mediaId)
                }
            } finally {
                trackPreferenceRestoreInFlight.remove(mediaId)
            }
        }
    }

    /**
     * Persists stable track identities, not transient Media3 group indexes.
     * Delay columns are preserved for compatibility only: storing them does not apply sync.
     * No delay controls are exposed until both playback paths support real timestamp offsets.
     */
    private fun persistTrackPreferences(
        audioTrackId: String? = null,
        updateAudio: Boolean = false,
        subtitleTrackId: String? = null,
        updateSubtitle: Boolean = false,
        subtitlesEnabled: Boolean? = null
    ) {
        val mediaId = currentMediaId?.takeIf(String::isNotBlank) ?: return
        viewModelScope.launch {
            val existing = runCatchingCancellable {
                mediaRepository.getTrackPreference(mediaId)
            }.getOrNull()
            if (currentMediaId != mediaId) return@launch
            val selectedAudio = _audioTracks.value.firstOrNull { it.selected }?.stableId
            val selectedSubtitle = _textTracks.value.firstOrNull { it.selected }?.stableId
            val preference = TrackPreferenceEntity(
                mediaId = mediaId,
                audioTrackId = if (updateAudio) audioTrackId else existing?.audioTrackId ?: selectedAudio,
                subtitleTrackId = if (updateSubtitle) subtitleTrackId else existing?.subtitleTrackId ?: selectedSubtitle,
                // Reserved schema values: do not silently discard older data or claim these apply delay.
                subtitleDelayMs = existing?.subtitleDelayMs ?: 0L,
                audioDelayMs = existing?.audioDelayMs ?: 0L,
                isSubtitleEnabled = subtitlesEnabled ?: existing?.isSubtitleEnabled ?: !_textTrackDisabled.value,
                externalSubtitleUri = existing?.externalSubtitleUri
            )
            trackPreferencesByMediaId[mediaId] = preference
            runCatchingCancellable { mediaRepository.saveTrackPreference(preference) }
        }
    }

    private fun stableTrackId(format: Format): String? {
        val formatId = format.id?.trim()?.takeIf(String::isNotEmpty)
        val parts = listOf(
            format.label.orEmpty().trim(),
            format.language.orEmpty().trim().lowercase(),
            format.sampleMimeType.orEmpty().trim().lowercase(),
            format.codecs.orEmpty().trim().lowercase(),
            format.channelCount.toString(),
            format.sampleRate.toString(),
            format.bitrate.toString()
        )
        if (formatId == null && parts.all { it.isBlank() || it == "-1" || it == "0" }) return null
        return buildString {
            if (formatId != null) append("id:").append(formatId).append('|')
            append(parts.joinToString("|"))
        }.take(512)
    }

    private fun buildTrackLabel(format: Format, index: Int): String {
        val language = format.language
        val label = format.label
        val parts = mutableListOf<String>()
        if (!label.isNullOrBlank()) parts += label
        if (!language.isNullOrBlank()) parts += language
        if (format.bitrate > 0) parts += "%d kbps".format(format.bitrate / 1000)
        if (format.channelCount > 0) parts += channelLabel(format.channelCount)
        if (parts.isEmpty()) parts += "Track ${index + 1}"
        return parts.joinToString(" • ")
    }

    private fun channelLabel(count: Int): String = when (count) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$count ch"
    }

    fun selectAudioTrack(descriptor: TrackDescriptor) {
        val player = _controller.value ?: return
        val group = lastGroups.getOrNull(descriptor.groupIndex) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(
                TrackSelectionOverride(group.mediaTrackGroup, descriptor.trackIndex)
            )
            .build()
        descriptor.stableId?.let {
            persistTrackPreferences(audioTrackId = it, updateAudio = true)
        }
    }

    fun selectTextTrack(descriptor: TrackDescriptor) {
        val player = _controller.value ?: return
        val group = lastGroups.getOrNull(descriptor.groupIndex) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(
                TrackSelectionOverride(group.mediaTrackGroup, descriptor.trackIndex)
            )
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        descriptor.stableId?.let {
            persistTrackPreferences(subtitleTrackId = it, updateSubtitle = true, subtitlesEnabled = true)
        }
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        val player = _controller.value ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .build()
        _textTrackDisabled.value = !enabled
        persistTrackPreferences(subtitlesEnabled = enabled)
    }

    // ----------------------------------------------------------------- stats

    private fun refreshStats() {
        val player = _controller.value ?: return
        var video: Format? = null
        var audio: Format? = null
        player.currentTracks.groups.forEach { group ->
            if (!group.isSelected) return@forEach
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> if (video == null) video = group.getTrackFormat(i)
                    C.TRACK_TYPE_AUDIO -> if (audio == null) audio = group.getTrackFormat(i)
                }
                break
            }
        }
        _stats.value = PlaybackStats(
            videoCodec = com.malekplay.core.ui.util.DecoderInfo.shortCodec(video?.sampleMimeType),
            videoMimeType = video?.sampleMimeType,
            videoDecoderName = player.sessionExtras.getString(
                com.malekplay.core.ui.util.DecoderInfo.KEY_VIDEO_DECODER_NAME
            ),
            videoDecoderAcceleration = com.malekplay.core.ui.util.DecoderInfo.accelerationForDecoderName(
                player.sessionExtras.getString(com.malekplay.core.ui.util.DecoderInfo.KEY_VIDEO_DECODER_NAME)
            ),
            videoDecoderError = player.sessionExtras.getString(
                com.malekplay.core.ui.util.DecoderInfo.KEY_VIDEO_DECODER_ERROR
            ),
            videoCodecs = video?.codecs,
            videoColorTransfer = video?.colorInfo?.colorTransfer,
            width = video?.width ?: 0,
            height = video?.height ?: 0,
            frameRate = video?.frameRate ?: 0f,
            bitrate = video?.bitrate?.toLong() ?: 0L,
            audioCodec = com.malekplay.core.ui.util.DecoderInfo.shortCodec(audio?.sampleMimeType),
            audioChannels = audio?.channelCount ?: 0,
            audioSampleRate = audio?.sampleRate ?: 0,
            containerBitrate = video?.bitrate?.toLong() ?: 0L
        )
    }

    // ----------------------------------------------------------- sleep timer

    fun setSleepTimer(minutes: Int) {
        require(minutes in 1..240) { "Sleep timer must be between 1 and 240 minutes" }
        sendSleepTimerCommand(minutes = minutes)
    }

    /** Pauses when the current item ends instead of after a fixed delay. */
    fun setSleepTimerEndOfEpisode() {
        sendSleepTimerCommand(endOfItem = true)
    }

    fun cancelSleepTimer() {
        sendSleepTimerCommand()
    }

    private fun sendSleepTimerCommand(minutes: Int = 0, endOfItem: Boolean = false) {
        _controller.value?.sendCustomCommand(PlaybackSleepTimer.command, Bundle().apply {
            putInt(PlaybackSleepTimer.KEY_MINUTES, minutes)
            putBoolean(PlaybackSleepTimer.KEY_END_OF_ITEM, endOfItem)
        })
    }

    // ------------------------------------------------------------ favourites

    fun toggleFavourite(mediaId: String) {
        viewModelScope.launch {
            runCatchingCancellable { userDataRepository.toggleFavourite(mediaId) }
        }
    }

    // ------------------------------------------------------------- bookmarks

    fun observeBookmarks(mediaId: String): Flow<List<BookmarkEntity>> = mediaRepository.observeBookmarks(mediaId)

    fun addBookmark(mediaId: String, positionMs: Long, label: String) {
        viewModelScope.launch {
            runCatchingCancellable { mediaRepository.addBookmark(mediaId, positionMs, label) }
        }
    }

    fun deleteBookmark(bookmarkId: Long) {
        viewModelScope.launch {
            runCatchingCancellable { mediaRepository.deleteBookmark(bookmarkId) }
        }
    }

    // --------------------------------------------------------------- A-B loop

    fun setAbStart() {
        _abStartMs.value = _controller.value?.currentPosition ?: 0L
        _abEndMs.value = null
    }

    fun setAbEnd() {
        val player = _controller.value ?: return
        val start = _abStartMs.value
        val position = player.currentPosition
        if (start == null || position <= start) return
        _abEndMs.value = position
        player.seekTo(start)
    }

    fun clearAbRepeat() {
        _abStartMs.value = null
        _abEndMs.value = null
    }

    private fun applyAbBounds(positionMs: Long) {
        val start = _abStartMs.value ?: return
        val end = _abEndMs.value ?: return
        if (positionMs >= end) _controller.value?.seekTo(start)
    }

    // -------------------------------------------------------------- progress

    /** Reads the saved resume point so the UI can offer "Resume from 12:34". */
    suspend fun savedPositionFor(mediaId: String): Long {
        val progress = runCatchingCancellable { mediaRepository.getProgress(mediaId) }.getOrNull()
            ?: return 0L
        if (progress.isCompleted) return 0L
        return progress.positionMs
    }

    /**
     * Restores the last speed used for this media item. The global preference is
     * only a fallback for first-time playback or missing progress records.
     */
    suspend fun savedPlaybackSpeedFor(mediaId: String, fallback: Float): Float {
        val safeFallback = PlaybackValuePolicy.normalizeSpeed(fallback)
        val progress = runCatchingCancellable { mediaRepository.getProgress(mediaId) }.getOrNull()
            ?: return safeFallback
        return PlaybackValuePolicy.normalizeSpeed(progress.playbackSpeed)
    }

    /** Loads one media row so the player can render its title and artwork. */
    suspend fun loadMedia(mediaId: String): DomainMedia? =
        runCatchingCancellable { mediaRepository.getMedia(mediaId) }.getOrNull()

    /**
     * Builds the complete local music queue for MediaSession controls.
     * A single-item queue disables the system's previous/next actions, even
     * when the user launched that song from the full Music library.
     */
    suspend fun loadAudioQueue(): List<DomainMedia> =
        mediaRepository.observeAudio().first().map { it.media }

    /** Builds the complete local video queue for in-player next/previous controls. */
    suspend fun loadVideoQueue(): List<DomainMedia> =
        mediaRepository.observeVideos().first().map { it.media }

    suspend fun toLibraryItems(uris: List<Uri>): List<LibraryItem> =
        runCatchingCancellable { mediaRepository.getMediaList(uris.map { it.toString() }) }
            .getOrDefault(emptyList())
            .map { LibraryItem(media = it) }

    fun currentMediaItem(): MediaItem? = _controller.value?.currentMediaItem

    fun saveOnlineSubtitleCredentials(apiKey: String, username: String, password: String) {
        runCatching { onlineSubtitleRepository.saveCredentials(apiKey, username, password) }
            .onSuccess {
                _onlineSubtitleCredentialsReady.value = true
                _onlineSubtitleError.value = null
                android.widget.Toast.makeText(app, com.malekplay.R.string.subtitle_credentials_saved, android.widget.Toast.LENGTH_SHORT).show()
            }
            .onFailure { err ->
                SubtitleErrorMapper.logFailure(SubtitlePipelineStage.SEARCH, err, provider = "opensubtitles", detail = "saveCredentials")
                _onlineSubtitleError.value = SubtitleErrorMapper.sanitizeCandidateText(err.message)
                    ?: app.getString(com.malekplay.R.string.error_credentials_save_failed)
            }
    }

    fun saveOnlineSubtitleProviderKeys(subdlKey: String, websiteKey: String) {
        runCatching { onlineSubtitleRepository.saveProviderApiKeys(subdlKey, websiteKey) }
            .onSuccess {
                _onlineSubtitleKeyStatus.value =
                    onlineSubtitleRepository.hasSubdlKey() to onlineSubtitleRepository.hasWebsiteKey()
                _onlineSubtitleError.value = null
                android.widget.Toast.makeText(
                    app,
                    app.getString(com.malekplay.R.string.subtitle_provider_keys_saved),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            .onFailure { err ->
                SubtitleErrorMapper.logFailure(SubtitlePipelineStage.SEARCH, err, detail = "saveProviderApiKeys")
                _onlineSubtitleError.value = SubtitleErrorMapper.sanitizeCandidateText(err.message)
                    ?: app.getString(com.malekplay.R.string.subtitle_provider_keys_save_failed)
            }
    }

    fun clearOnlineSubtitlePreview() {
        onlineSubtitlePreviewGeneration++
        onlineSubtitlePreviewJob?.cancel()
        onlineSubtitlePreviewJob = null
        _onlineSubtitlePreviewKey.value = null
        _onlineSubtitlePreviewLines.value = emptyList()
        _onlineSubtitlePreviewLoading.value = false
        _onlineSubtitlePreviewError.value = null
    }

    fun previewOnlineSubtitle(subtitle: OnlineSubtitle) {
        val key = subtitle.provider + ":" + subtitle.sourceId
        if (_onlineSubtitlePreviewKey.value == key && _onlineSubtitlePreviewLines.value.isNotEmpty()) {
            clearOnlineSubtitlePreview()
            return
        }
        val targetMediaId = currentMediaId
        onlineSubtitlePreviewJob?.cancel()
        val generation = ++onlineSubtitlePreviewGeneration
        onlineSubtitlePreviewJob = viewModelScope.launch {
            _onlineSubtitlePreviewKey.value = key
            _onlineSubtitlePreviewLines.value = emptyList()
            _onlineSubtitlePreviewLoading.value = true
            _onlineSubtitlePreviewError.value = null
            try {
                val lines = withContext(Dispatchers.IO) {
                    onlineSubtitleRepository.previewSubtitleLines(subtitle, maxCues = 6)
                }
                if (generation == onlineSubtitlePreviewGeneration &&
                    currentMediaId == targetMediaId &&
                    _onlineSubtitlePreviewKey.value == key
                ) {
                    _onlineSubtitlePreviewLines.value = lines
                    if (lines.isEmpty()) {
                        _onlineSubtitlePreviewError.value =
                            app.getString(com.malekplay.R.string.subtitle_preview_empty)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.DOWNLOAD,
                    error = error,
                    provider = subtitle.provider,
                    detail = "previewOnlineSubtitle"
                )
                if (generation == onlineSubtitlePreviewGeneration &&
                    currentMediaId == targetMediaId &&
                    _onlineSubtitlePreviewKey.value == key
                ) {
                    _onlineSubtitlePreviewError.value = SubtitleErrorMapper.toUserMessage(
                        context = app,
                        stage = SubtitlePipelineStage.DOWNLOAD,
                        error = error,
                        provider = subtitle.provider
                    )
                }
            } finally {
                if (generation == onlineSubtitlePreviewGeneration) {
                    if (_onlineSubtitlePreviewKey.value == key) {
                        _onlineSubtitlePreviewLoading.value = false
                    }
                    onlineSubtitlePreviewJob = null
                }
            }
        }
    }

    fun clearOnlineSubtitleEpisodeGuide() {
        onlineSubtitleGuideRequestId++
        _onlineSubtitleEpisodeGuide.value = null
        _onlineSubtitleGuideLoading.value = false
        _onlineSubtitleGuideError.value = null
    }

    fun loadOnlineSubtitleEpisodeGuide(title: String, forceRefresh: Boolean = false) {
        if (_onlineSubtitleGuideLoading.value) return
        val requestId = ++onlineSubtitleGuideRequestId
        val targetMediaId = currentMediaId
        viewModelScope.launch {
            _onlineSubtitleGuideLoading.value = true
            _onlineSubtitleGuideError.value = null
            if (!forceRefresh) _onlineSubtitleEpisodeGuide.value = null
            try {
                val guide = withContext(Dispatchers.IO) {
                    onlineSubtitleRepository.searchTvEpisodeGuide(title, forceRefresh)
                }
                if (requestId != onlineSubtitleGuideRequestId || currentMediaId != targetMediaId) return@launch
                _onlineSubtitleEpisodeGuide.value = guide
                if (guide == null) {
                    _onlineSubtitleGuideError.value =
                        app.getString(com.malekplay.R.string.subtitle_guide_not_found)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                SubtitleErrorMapper.logFailure(SubtitlePipelineStage.SEARCH, error, provider = "tvmaze", detail = "loadEpisodeGuide")
                if (requestId == onlineSubtitleGuideRequestId && currentMediaId == targetMediaId) {
                    _onlineSubtitleGuideError.value = if (
                        forceRefresh && _onlineSubtitleEpisodeGuide.value != null
                    ) {
                        app.getString(com.malekplay.R.string.subtitle_guide_refresh_failed_cached)
                    } else {
                        app.getString(com.malekplay.R.string.subtitle_guide_load_failed)
                    }
                }
            } finally {
                if (requestId == onlineSubtitleGuideRequestId) {
                    _onlineSubtitleGuideLoading.value = false
                }
            }
        }
    }

    fun searchOnlineSubtitles(title: String, language: String, season: Int?, episode: Int?) {
        val targetMediaId = currentMediaId
        onlineSubtitleSearchJob?.cancel()
        val generation = ++onlineSubtitleSearchGeneration
        onlineSubtitleSearchJob = viewModelScope.launch {
            _onlineSubtitleLoading.value = true
            _onlineSubtitleError.value = null
            _subtitleTranslationError.value = null
            _onlineSubtitleResults.value = emptyList()
            try {
                // The database media id is not necessarily a URI. Prefer the actual
                // Media3 item's local content/file URI so SubDL can match the release filename.
                val sourceUri = _controller.value?.currentMediaItem?.localConfiguration?.uri
                    ?.takeIf { it.scheme == "file" || it.scheme == "content" }
                    ?: currentMediaId?.let { raw ->
                        runCatching { Uri.parse(raw) }.getOrNull()
                            ?.takeIf { it.scheme == "file" || it.scheme == "content" }
                    }
                val results = withContext(Dispatchers.IO) {
                    onlineSubtitleRepository.searchAutomatic(title, language, season, episode, sourceUri)
                }
                // A slow provider response must never populate the sheet for a different video.
                if (generation != onlineSubtitleSearchGeneration || currentMediaId != targetMediaId) return@launch
                _onlineSubtitleResults.value = results
                if (results.isEmpty()) {
                    _onlineSubtitleError.value =
                        app.getString(com.malekplay.R.string.subtitle_search_empty)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                SubtitleErrorMapper.logFailure(
                    stage = SubtitlePipelineStage.SEARCH,
                    error = error,
                    detail = "searchOnlineSubtitles"
                )
                if (generation == onlineSubtitleSearchGeneration && currentMediaId == targetMediaId) {
                    _onlineSubtitleError.value = SubtitleErrorMapper.toUserMessage(
                        context = app,
                        stage = SubtitlePipelineStage.SEARCH,
                        error = error
                    )
                }
            } finally {
                if (generation == onlineSubtitleSearchGeneration) {
                    _onlineSubtitleLoading.value = false
                    onlineSubtitleSearchJob = null
                }
            }
        }
    }

    fun downloadOnlineSubtitle(subtitle: OnlineSubtitle) {
        if (_onlineSubtitleLoading.value) return
        val targetMediaId = currentMediaId
            ?: _controller.value?.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
            ?: run {
                _onlineSubtitleError.value =
                    app.getString(com.malekplay.R.string.subtitle_no_active_video)
                return
            }
        onlineSubtitleDownload.launch(
            mediaId = targetMediaId,
            onStart = {
                _onlineSubtitleLoading.value = true
                _onlineSubtitleError.value = null
                _subtitleTranslationError.value = null
            },
            onFailure = { error ->
                SubtitleErrorMapper.logFailure(
                    SubtitlePipelineStage.DOWNLOAD, error, subtitle.provider, "downloadOnlineSubtitle"
                )
                _onlineSubtitleError.value = SubtitleErrorMapper.toUserMessage(
                    app, SubtitlePipelineStage.DOWNLOAD, error, subtitle.provider
                )
            },
            onFinish = { _onlineSubtitleLoading.value = false }
        ) { isCurrent ->
                val uri = withContext(Dispatchers.IO) { onlineSubtitleRepository.download(subtitle) }
                // A subtitle download may finish after an automatic/manual
                // queue transition. Keep it scoped to the item it was requested for.
                if (!isCurrent()) return@launch
                val normalizedLang = SubtitleQueryCleaner.normalizeLanguage(subtitle.language)
                    .takeIf { it.isNotBlank() } ?: "und"
                if (!addExternalSubtitleForMedia(
                        uri = uri,
                        targetMediaId = targetMediaId,
                        rememberAsTranslationSource = true,
                        subtitleLanguage = normalizedLang,
                        subtitleLabel = subtitle.release.take(80)
                    )) {
                    _onlineSubtitleError.value = SubtitleErrorMapper.sanitizeCandidateText(_playerError.value)
                        ?: app.getString(com.malekplay.R.string.subtitle_attach_failed)
                    return@launch
                }
                android.widget.Toast.makeText(
                    app,
                    app.getString(com.malekplay.R.string.subtitle_download_apply_success),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
        }
    }

    /** Downloads a foreign subtitle and translates it locally in one guarded operation. */
    fun downloadAndTranslateOnlineSubtitleToArabic(subtitle: OnlineSubtitle) {
        if (_onlineSubtitleLoading.value || _subtitleTranslationLoading.value) return
        val sourceLanguage = com.malekplay.network.SubtitleQueryCleaner.normalizeLanguage(subtitle.language)
        if (sourceLanguage == "ar") {
            _onlineSubtitleError.value =
                app.getString(com.malekplay.R.string.subtitle_already_arabic)
            return
        }
        val targetMediaId = currentMediaId
            ?: _controller.value?.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
            ?: run {
                _onlineSubtitleError.value =
                    app.getString(com.malekplay.R.string.subtitle_no_active_video)
                return
            }
        val generation = ++subtitleTranslationGeneration
        var stage = SubtitlePipelineStage.DOWNLOAD
        subtitleTranslationJob = onlineSubtitleDownload.launch(
            mediaId = targetMediaId,
            onStart = {
                _onlineSubtitleLoading.value = true
                _subtitleTranslationLoading.value = true
                _onlineSubtitleError.value = null
                _subtitleTranslationError.value = null
                _subtitleTranslationCompletedCues.value = 0
                _subtitleTranslationTotalCues.value = 0
            },
            onFailure = { error ->
                SubtitleErrorMapper.logFailure(
                    stage, error, subtitle.provider, "downloadAndTranslateOnlineSubtitleToArabic"
                )
                _subtitleTranslationError.value = SubtitleErrorMapper.toUserMessage(
                    app, stage, error, subtitle.provider
                )
            },
            onFinish = {
                if (generation == subtitleTranslationGeneration) {
                    _onlineSubtitleLoading.value = false
                    _subtitleTranslationLoading.value = false
                    subtitleTranslationJob = null
                }
            }
        ) { isCurrent ->
                val downloaded = withContext(Dispatchers.IO) {
                    onlineSubtitleRepository.download(subtitle)
                }
                if (!isCurrent()) return@launch
                stage = SubtitlePipelineStage.TRANSLATION
                val translated = withContext(Dispatchers.IO) {
                    subtitleTranslationEngine.translateSrtToArabic(
                        downloaded,
                        sourceLanguage
                    ) { completed, total ->
                        viewModelScope.launch {
                            if (isCurrent()) {
                                _subtitleTranslationCompletedCues.value = completed
                                _subtitleTranslationTotalCues.value = total
                            }
                        }
                    }
                }
                if (!isCurrent()) return@launch
                stage = SubtitlePipelineStage.PLAYER_BINDING
                if (!addExternalSubtitleForMedia(
                        uri = translated,
                        targetMediaId = targetMediaId,
                        rememberAsTranslationSource = false,
                        subtitleLanguage = "ar",
                        subtitleLabel = app.getString(com.malekplay.R.string.subtitle_translated_arabic_label)
                    )) {
                    _subtitleTranslationError.value = SubtitleErrorMapper.sanitizeCandidateText(_playerError.value)
                        ?: app.getString(com.malekplay.R.string.subtitle_video_changed_attach_translated)
                    return@launch
                }
                // Keep the downloaded foreign subtitle as the source for a later
                // re-translation only after the Arabic track was attached successfully.
                translationSourceSubtitleUri = downloaded
                _subtitleTranslationAvailable.value = true
                android.widget.Toast.makeText(
                    app,
                    app.getString(com.malekplay.R.string.subtitle_download_translate_success),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
        }
    }

    override fun onCleared() {
        onlineSubtitleDownload.cancel()
        tickerJob?.cancel()
        videoDiagnosticsPollingJob?.cancel()
        dlnaPollingJob?.cancel()
        _dlnaPlayback.value.activeDevice?.let { remoteDevice ->
            // ViewModel scope is cancelled as this method returns. Use a bounded,
            // one-shot IO scope to release the receiver session on screen teardown.
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
            ).launch {
                kotlinx.coroutines.withTimeoutOrNull(DLNA_STOP_TIMEOUT_MS) {
                    runCatchingCancellable { dlnaPlaybackController.stop(remoteDevice) }
                }
            }
        }
        _controller.value?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        _controller.value = null
        super.onCleared()
    }

    private companion object {
        const val LOG_TAG = "MalekPlayPlayer"
        // A one-second UI snapshot is sufficient for the seek bar and halves ticker wakeups.
        const val TICK_INTERVAL_MS = 1_000L
        const val VIDEO_DIAGNOSTICS_POLL_INTERVAL_MS = 500L
        const val DLNA_POLL_INTERVAL_MS = 1_500L
        const val DLNA_RETRY_INTERVAL_MS = 3_000L
        const val DLNA_FAILURES_BEFORE_DISCONNECT = 2
        const val DLNA_STOP_TIMEOUT_MS = 10_000L

    }
}


/** Preserve structured coroutine cancellation when converting recoverable failures. */
private suspend fun <T> runCatchingCancellable(
    block: suspend () -> T
): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}
