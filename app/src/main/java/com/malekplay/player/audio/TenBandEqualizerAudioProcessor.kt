package com.malekplay.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Device-independent ten-band PCM equalizer used by Media3's AudioSink.
 *
 * Processing is deliberately limited to decoded 16-bit PCM. Encoded passthrough
 * and unsupported PCM formats are not modified, and the UI can inspect metrics
 * to avoid claiming that an effect was applied when no PCM frames were processed.
 */
@UnstableApi
class TenBandEqualizerAudioProcessor : BaseAudioProcessor() {

    data class Metrics(
        val configured: Boolean = false,
        val sampleRateHz: Int = 0,
        val processedBuffers: Long = 0,
        val processedFrames: Long = 0,
        val effectFrames: Long = 0,
        val lastBufferFrameCount: Int = 0
    )

    private data class Coefficients(
        val b0: Float = 1f,
        val b1: Float = 0f,
        val b2: Float = 0f,
        val a1: Float = 0f,
        val a2: Float = 0f
    )

    private class FilterState {
        var z1 = 0f
        var z2 = 0f
        fun clear() { z1 = 0f; z2 = 0f }
    }

    @Volatile private var requestedBandsMb = IntArray(BAND_COUNT)
    @Volatile private var bassBoostDb = 0
    @Volatile private var loudnessGainDb = 0
    @Volatile private var coefficients = Array(BAND_COUNT) { Coefficients() }
    @Volatile private var linearGain = 1f
    @Volatile private var spectrumCaptureEnabled = false

    // Written by onConfigure/onReset on the audio thread but read by the UI
    // thread inside rebuildCoefficients() (slider drags). Without @Volatile a
    // drag could rebuild the biquads for a stale (or zero) sample rate.
    @Volatile private var sampleRate = 0
    @Volatile private var channelCount = 0
    private var states = emptyArray<Array<FilterState>>()
    /** Set when the effect path has fed the biquad delay lines, cleared after zeroing them. */
    private var filterStateDirty = false
    private var buffersProcessed = 0L
    private var framesProcessed = 0L
    @Volatile private var framesWithEffects = 0L
    private var spectrumSmoothed = FloatArray(SPECTRUM_BAR_COUNT)
    private var lastSpectrumEmitNs = 0L
    private var lowPassState = 0f
    private var prevSampleState = 0f

    private val _metrics = MutableStateFlow(Metrics())
    val metrics: StateFlow<Metrics> = _metrics.asStateFlow()

    private val _pcmSpectrum = MutableStateFlow(FloatArray(SPECTRUM_BAR_COUNT))
    /** Legacy name: 32 interpolated bars for approximate PCM energy, not FFT bins. */
    val pcmSpectrum: StateFlow<FloatArray> = _pcmSpectrum.asStateFlow()

    fun setSpectrumCaptureEnabled(enabled: Boolean) {
        // The screens call this from LaunchedEffect on every recomposition that
        // re-enters the key; skip the reset when capture is already off so the
        // spectrum StateFlow is not republished with a fresh zero array.
        if (!enabled && !spectrumCaptureEnabled) return
        spectrumCaptureEnabled = enabled
        if (!enabled) {
            clearSpectrumSnapshot()
        }
    }

    /** Clears the published spectrum snapshot and analysis state without changing the capture flag. */
    fun clearSpectrumSnapshot() {
        spectrumSmoothed.fill(0f)
        lowPassState = 0f
        prevSampleState = 0f
        lastSpectrumEmitNs = 0L
        if (_pcmSpectrum.value.any { it != 0f }) _pcmSpectrum.value = FloatArray(SPECTRUM_BAR_COUNT)
    }

    fun setBandsMillibels(values: List<Int>) {
        val next = IntArray(BAND_COUNT) { index ->
            values.getOrNull(index)?.coerceIn(MIN_BAND_MB, MAX_BAND_MB) ?: 0
        }
        // The equalizer sheet emits one call per drag event. Rebuilding ten
        // biquads and republishing a StateFlow for an unchanged list burned
        // audio-thread time for nothing.
        if (next.contentEquals(requestedBandsMb)) return
        requestedBandsMb = next
        resetEffectMetrics()
        rebuildCoefficients()
    }

    fun setBassBoost(value: Int) {
        val next = value.coerceIn(0, MAX_BASS_BOOST_DB)
        if (next == bassBoostDb) return
        bassBoostDb = next
        resetEffectMetrics()
        rebuildCoefficients()
    }

    fun setLoudnessGain(value: Int) {
        val next = value.coerceIn(0, MAX_LOUDNESS_DB)
        if (next == loudnessGainDb) return
        loudnessGainDb = next
        linearGain = 10f.pow(loudnessGainDb / 20f)
        resetEffectMetrics()
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0
        ) {
            sampleRate = 0
            channelCount = 0
            states = emptyArray()
            _metrics.value = Metrics(configured = false)
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        states = Array(channelCount) { Array(BAND_COUNT) { FilterState() } }
        filterStateDirty = false
        buffersProcessed = 0L
        framesProcessed = 0L
        framesWithEffects = 0L
        rebuildCoefficients()
        _metrics.value = Metrics(configured = true, sampleRateHz = sampleRate)
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        resetFilterStateOnAudioThread()
        spectrumSmoothed.fill(0f)
        lowPassState = 0f
        prevSampleState = 0f
        if (spectrumCaptureEnabled) _pcmSpectrum.value = FloatArray(SPECTRUM_BAR_COUNT)
    }

    override fun onReset() {
        sampleRate = 0
        channelCount = 0
        states = emptyArray()
        filterStateDirty = false
        spectrumSmoothed.fill(0f)
        lowPassState = 0f
        prevSampleState = 0f
        _pcmSpectrum.value = FloatArray(SPECTRUM_BAR_COUNT)
        _metrics.value = Metrics()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        if (byteCount <= 0) return

        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val output = replaceOutputBuffer(byteCount).order(ByteOrder.nativeOrder())
        val channels = channelCount
        if (channels <= 0 || byteCount % (2 * channels) != 0) {
            // Preserve unusual/truncated buffers exactly rather than corrupting PCM.
            output.put(input)
            output.flip()
            return
        }

        val filterCoefficients = coefficients
        val gain = linearGain
        val effectEnabled = hasAudibleEffect()
        val frameCount = byteCount / (2 * channels)
        if (!effectEnabled) {
            // Exact byte-for-byte bypass when every control is neutral.
            // Zero the delay lines once on the way out: otherwise the stale z1/z2
            // energy from the last boosted buffer made re-enabling the equalizer
            // start with an audible click/pop.
            if (filterStateDirty) {
                clearFilterState()
                filterStateDirty = false
            }
            output.put(input)
            output.flip()
            if (spectrumCaptureEnabled) publishPcmSpectrum(output, channels)
            buffersProcessed++
            framesProcessed += frameCount
            if (buffersProcessed == 1L || buffersProcessed % METRICS_UPDATE_INTERVAL == 0L) {
                _metrics.value = Metrics(
                    configured = true,
                    sampleRateHz = sampleRate,
                    processedBuffers = buffersProcessed,
                    processedFrames = framesProcessed,
                    effectFrames = framesWithEffects,
                    lastBufferFrameCount = frameCount
                )
            }
            return
        }
        filterStateDirty = true
        var frame = 0
        while (input.remaining() >= 2) {
            val channel = frame % channels
            val source = input.short.toFloat() / 32768f
            var value = source
            val channelStates = states[channel]
            for (band in 0 until BAND_COUNT) {
                val c = filterCoefficients[band]
                val state = channelStates[band]
                val filtered = c.b0 * value + state.z1
                state.z1 = c.b1 * value - c.a1 * filtered + state.z2
                state.z2 = c.b2 * value - c.a2 * filtered
                value = filtered
            }
            value *= gain
            // Soft limiting protects against clipping when several bands and gain
            // are boosted together, without hard-clipping ordinary programme peaks.
            val magnitude = abs(value)
            if (magnitude > LIMITER_THRESHOLD) {
                value = (if (value < 0f) -1f else 1f) *
                    (LIMITER_THRESHOLD + LIMITER_HEADROOM *
                        tanh((magnitude - LIMITER_THRESHOLD) / LIMITER_HEADROOM))
            }
            output.putShort((value.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
            if (channel == channels - 1) frame++
        }
        input.position(input.limit())
        output.flip()
        if (spectrumCaptureEnabled) publishPcmSpectrum(output, channels)

        buffersProcessed++
        framesProcessed += frameCount
        if (effectEnabled) framesWithEffects += frameCount
        if (buffersProcessed == 1L || buffersProcessed % METRICS_UPDATE_INTERVAL == 0L) {
            _metrics.value = Metrics(
                configured = true,
                sampleRateHz = sampleRate,
                processedBuffers = buffersProcessed,
                processedFrames = framesProcessed,
                effectFrames = framesWithEffects,
                lastBufferFrameCount = frameCount
            )
        }
    }

    @Synchronized
    private fun rebuildCoefficients() {
        val rate = sampleRate
        if (rate <= 0) return
        val gains = requestedBandsMb
        coefficients = Array(BAND_COUNT) { index ->
            val frequency = BAND_FREQUENCIES_HZ[index]
            val bassContribution = when (index) {
                0 -> bassBoostDb
                1 -> bassBoostDb
                2 -> bassBoostDb / 2
                else -> 0
            }
            peakingFilter(
                sampleRate = rate,
                frequencyHz = frequency,
                gainDb = (gains[index] / 100f) + bassContribution
            )
        }
    }

    private fun hasAudibleEffect(): Boolean =
        loudnessGainDb > 0 || bassBoostDb > 0 || requestedBandsMb.any { it != 0 }

    @Synchronized
    private fun resetEffectMetrics() {
        framesWithEffects = 0L
        _metrics.value = _metrics.value.copy(effectFrames = 0L)
    }

    private fun clearFilterState() {
        states.forEach { channel -> channel.forEach(FilterState::clear) }
    }

    private fun resetFilterStateOnAudioThread() {
        clearFilterState()
        filterStateDirty = false
    }

    private fun publishPcmSpectrum(outputBuffer: ByteBuffer, channels: Int) {
        val nowNs = System.nanoTime()
        if (lastSpectrumEmitNs != 0L && nowNs - lastSpectrumEmitNs < SPECTRUM_EMIT_INTERVAL_NS) return
        val totalShorts = outputBuffer.remaining() / 2
        if (totalShorts <= 0 || channels <= 0) return

        val snap = outputBuffer.asReadOnlyBuffer().order(outputBuffer.order())
        val totalFrames = totalShorts / channels
        val strideFrames = maxOf(1, totalFrames / 256)
        var bassAccum = 0f
        var midAccum = 0f
        var highAccum = 0f
        var count = 0
        var lp = lowPassState
        var prev = prevSampleState

        var frame = 0
        while (frame < totalFrames) {
            val byteIndex = frame * channels * 2
            if (byteIndex + 1 >= snap.limit()) break
            val sample = snap.getShort(byteIndex).toFloat() / 32768f
            lp += 0.14f * (sample - lp)
            val high = sample - prev
            val mid = sample - lp - high * 0.45f
            prev = sample
            bassAccum += abs(lp)
            midAccum += abs(mid)
            highAccum += abs(high)
            count++
            frame += strideFrames
        }
        lowPassState = lp
        prevSampleState = prev
        if (count <= 0) return

        val bassLevel = ((bassAccum / count) * 3.1f).coerceIn(0f, 1f)
        val midLevel = ((midAccum / count) * 3.6f).coerceIn(0f, 1f)
        val highLevel = ((highAccum / count) * 4.2f).coerceIn(0f, 1f)

        val bars = FloatArray(SPECTRUM_BAR_COUNT)
        for (i in 0 until SPECTRUM_BAR_COUNT) {
            val ratio = i.toFloat() / (SPECTRUM_BAR_COUNT - 1)
            val centerWeighted = when {
                ratio < 0.35f -> {
                    val t = ratio / 0.35f
                    bassLevel * (1f - t * 0.35f) + midLevel * (t * 0.35f)
                }
                ratio < 0.72f -> {
                    val t = (ratio - 0.35f) / 0.37f
                    midLevel * (1f - t * 0.35f) + highLevel * (t * 0.25f) + bassLevel * 0.1f
                }
                else -> {
                    val t = (ratio - 0.72f) / 0.28f
                    highLevel * (0.65f + 0.35f * t) + midLevel * (0.35f * (1f - t))
                }
            }
            // These 32 display values interpolate only three coarse PCM energy estimates;
            // they are not frequency bins and must not be animated independently of input.
            val target = centerWeighted.coerceIn(0f, 1f)
            val smoothed = target * 0.62f + spectrumSmoothed[i] * 0.38f
            spectrumSmoothed[i] = smoothed
            bars[i] = smoothed
        }
        lastSpectrumEmitNs = nowNs
        _pcmSpectrum.value = bars
    }

    private fun peakingFilter(sampleRate: Int, frequencyHz: Int, gainDb: Float): Coefficients {
        if (abs(gainDb) < 0.001f || frequencyHz >= sampleRate * NYQUIST_GUARD) {
            return Coefficients()
        }
        val frequency = frequencyHz.toFloat().coerceAtMost(sampleRate * NYQUIST_GUARD)
        val a = 10.0.pow((gainDb / 40.0).toDouble()).toFloat()
        val omega = (2.0 * PI * frequency / sampleRate).toFloat()
        val sinOmega = sin(omega)
        val cosOmega = cos(omega)
        val alpha = sinOmega / (2f * FILTER_Q)
        val a0 = 1f + alpha / a
        if (!a0.isFinite() || a0 == 0f) return Coefficients()
        return Coefficients(
            b0 = (1f + alpha * a) / a0,
            b1 = (-2f * cosOmega) / a0,
            b2 = (1f - alpha * a) / a0,
            a1 = (-2f * cosOmega) / a0,
            a2 = (1f - alpha / a) / a0
        )
    }

    companion object {
        const val BAND_COUNT = 10
        const val SPECTRUM_BAR_COUNT = 32
        const val SPECTRUM_EMIT_INTERVAL_NS = 28_000_000L
        const val MIN_BAND_MB = -1_200
        const val MAX_BAND_MB = 1_200
        const val MAX_BASS_BOOST_DB = 8
        const val MAX_LOUDNESS_DB = 12
        const val METRICS_UPDATE_INTERVAL = 16L
        const val LIMITER_THRESHOLD = 0.94f
        const val LIMITER_HEADROOM = 0.06f
        const val FILTER_Q = 1.0f
        const val NYQUIST_GUARD = 0.45f
        val BAND_FREQUENCIES_HZ = intArrayOf(31, 62, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)
    }
}
