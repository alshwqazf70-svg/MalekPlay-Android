package com.malekplay.player.audio

import android.content.Context
import android.media.audiofx.Virtualizer
import android.util.Log
import com.malekplay.domain.model.EqualizerPreset
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "AudioEffects"

/** Owns software DSP and the optional platform virtualizer for one Media3 session. */
@UnstableApi
class AudioEffectsController(
    /** Only used to localise the route label; unit tests construct this without a Context. */
    private val context: Context? = null
) {

    private val detectingLabel: String
        get() = context?.getString(com.malekplay.R.string.player_equalizer_route_detecting)
            ?: "Detecting audio output"

    private val unknownLabel: String
        get() = context?.getString(com.malekplay.R.string.player_equalizer_route_unknown)
            ?: "Unknown audio output"

    private var virtualizer: Virtualizer? = null
    private var currentSessionId = 0
    private var bands = List(TenBandEqualizerAudioProcessor.BAND_COUNT) { 0 }
    private var bassStrength = 0
    private var virtualizerStrength = 0
    private var loudnessGain = 0

    /** This processor is installed in the service's DefaultAudioSink before playback starts. */
    val softwareEqualizerProcessor = TenBandEqualizerAudioProcessor()

    private val _available = MutableStateFlow(false)
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private val _bandCount = MutableStateFlow(TenBandEqualizerAudioProcessor.BAND_COUNT)
    val bandCount: StateFlow<Int> = _bandCount.asStateFlow()

    private val _levelRange = MutableStateFlow(
        TenBandEqualizerAudioProcessor.MIN_BAND_MB to TenBandEqualizerAudioProcessor.MAX_BAND_MB
    )
    val levelRange: StateFlow<Pair<Int, Int>> = _levelRange.asStateFlow()

    private val _virtualizerSupported = MutableStateFlow(false)
    val virtualizerSupported: StateFlow<Boolean> = _virtualizerSupported.asStateFlow()

    private val _outputRouteLabel = MutableStateFlow(detectingLabel)
    val outputRouteLabel: StateFlow<String> = _outputRouteLabel.asStateFlow()

    val processingMetrics: StateFlow<TenBandEqualizerAudioProcessor.Metrics> =
        softwareEqualizerProcessor.metrics

    /** Legacy field name: approximate three-region PCM energy bars, not a 32-band FFT. */
    val pcmSpectrum: StateFlow<FloatArray> = softwareEqualizerProcessor.pcmSpectrum

    /**
     * Called both from the audio-effects screen's LaunchedEffect (main thread) and
     * from startVisualizer/stopVisualizer/release (which hold this controller's
     * monitor). Without the lock the two paths could interleave so that the UI
     * turned capture off while release() turned it back on, leaving a released
     * controller publishing a live spectrum.
     */
    @Synchronized
    fun setPcmSpectrumEnabled(enabled: Boolean) {
        softwareEqualizerProcessor.setSpectrumCaptureEnabled(enabled)
    }

    /** Compatibility alias for callers of the former platform visualizer API. */
    val waveform: StateFlow<FloatArray> = pcmSpectrum

    @Synchronized
    fun attach(audioSessionId: Int) {
        if (audioSessionId <= 0) {
            if (currentSessionId != 0) {
                releaseSessionEffects()
            }
            return
        }
        if (audioSessionId == currentSessionId) return
        releaseSessionEffects()
        currentSessionId = audioSessionId

        virtualizer = runCatching {
            val created = Virtualizer(0, audioSessionId)
            try {
                created.apply {
                    _virtualizerSupported.value = strengthSupported
                    if (strengthSupported) {
                        setStrength(virtualizerStrength.coerceIn(0, 1000).toShort())
                        enabled = virtualizerStrength > 0
                    } else {
                        enabled = false
                    }
                }
            } catch (error: Throwable) {
                // Assignment to virtualizer has not happened yet: release this
                // native effect here if any post-construction setup step fails.
                runCatching { created.release() }
                throw error
            }
        }.onFailure {
            _virtualizerSupported.value = false
            Log.w(TAG, "Virtualizer unavailable for audio session", it)
        }.getOrNull()

        _available.value = true // The software DSP is available for decoded PCM.
        softwareEqualizerProcessor.setBandsMillibels(bands)
        softwareEqualizerProcessor.setBassBoost(bassStrength)
        softwareEqualizerProcessor.setLoudnessGain(loudnessGain)
    }

    @Synchronized
    fun setBands(values: List<Int>) {
        bands = List(TenBandEqualizerAudioProcessor.BAND_COUNT) { index ->
            values.getOrNull(index)?.coerceIn(
                TenBandEqualizerAudioProcessor.MIN_BAND_MB,
                TenBandEqualizerAudioProcessor.MAX_BAND_MB
            ) ?: 0
        }
        softwareEqualizerProcessor.setBandsMillibels(bands)
    }

    @Synchronized
    fun applyPreset(preset: EqualizerPreset) {
        bands = preset.bands.take(TenBandEqualizerAudioProcessor.BAND_COUNT)
            .map { it.coerceIn(
                TenBandEqualizerAudioProcessor.MIN_BAND_MB,
                TenBandEqualizerAudioProcessor.MAX_BAND_MB
            ) }
            .let { values ->
                List(TenBandEqualizerAudioProcessor.BAND_COUNT) { values.getOrElse(it) { 0 } }
            }
        softwareEqualizerProcessor.setBandsMillibels(bands)
    }

    @Synchronized
    fun setBassBoost(strength: Int) {
        bassStrength = strength.coerceIn(0, 1000)
        softwareEqualizerProcessor.setBassBoost(
            (bassStrength / 1000f * TenBandEqualizerAudioProcessor.MAX_BASS_BOOST_DB).toInt()
        )
    }

    @Synchronized
    fun setVirtualizer(strength: Int) {
        virtualizerStrength = strength.coerceIn(0, 1000)
        val effect = virtualizer
        if (effect == null || !_virtualizerSupported.value) {
            Log.i(TAG, "Virtualizer not applied: effect unsupported for current session")
            return
        }
        runCatching {
            effect.setStrength(virtualizerStrength.toShort())
            effect.enabled = virtualizerStrength > 0
        }.onFailure { Log.w(TAG, "Virtualizer update failed", it) }
    }

    @Synchronized
    fun setLoudness(gainDb: Int) {
        loudnessGain = gainDb.coerceIn(0, TenBandEqualizerAudioProcessor.MAX_LOUDNESS_DB)
        softwareEqualizerProcessor.setLoudnessGain(loudnessGain)
    }

    /** Called by PlaybackService when Android reports a change in connected outputs. */
    fun updateOutputRoute(label: String) {
        _outputRouteLabel.value = label.ifBlank { unknownLabel }
    }

    @Synchronized
    fun startVisualizer() {
        setPcmSpectrumEnabled(true)
    }

    @Synchronized
    fun stopVisualizer() {
        setPcmSpectrumEnabled(false)
    }

    @Synchronized
    fun release() {
        releaseSessionEffects()
        stopVisualizer()
        // Drop any last captured frame even when capture had already been turned
        // off, so a released controller never exposes stale spectrum bars.
        softwareEqualizerProcessor.clearSpectrumSnapshot()
        _available.value = false
    }

    private fun releaseSessionEffects() {
        runCatching { virtualizer?.release() }
        virtualizer = null
        currentSessionId = 0
        _virtualizerSupported.value = false
        _available.value = false
    }

    companion object {
        const val VISUALIZER_CAPTURE_RATE_HZ = 10
    }
}
