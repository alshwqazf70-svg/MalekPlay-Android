package com.malekplay.player.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class TenBandEqualizerAudioProcessorTest {

    @Test
    fun neutralSettingsPassPcmThroughBitExactly() {
        val processor = TenBandEqualizerAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()

        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        val samples = shortArrayOf(1_234, -2_345, 32_000, -32_000)
        samples.forEach(input::putShort)
        input.flip()

        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())

        samples.forEach { expected -> assertEquals(expected, output.short) }
        assertEquals(0L, processor.metrics.value.effectFrames)
        assertEquals(2L, processor.metrics.value.processedFrames)
    }

    @Test
    fun tenBandGainChangesPcmAndCountsEffectFrames() {
        val processor = TenBandEqualizerAudioProcessor()
        processor.setBandsMillibels(List(10) { index -> if (index == 5) 900 else 0 })
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        processor.flush()

        val input = ByteBuffer.allocateDirect(4_800 * 2).order(ByteOrder.nativeOrder())
        repeat(4_800) { index ->
            val sample = (sin(2.0 * PI * 1_000.0 * index / 48_000.0) * 8_000.0).toInt()
            input.putShort(sample.toShort())
        }
        input.flip()
        val originalSample = input.getShort(24)

        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())

        assertTrue(originalSample != output.getShort(24))
        assertEquals(4_800L, processor.metrics.value.processedFrames)
        assertEquals(4_800L, processor.metrics.value.effectFrames)
        assertTrue(processor.metrics.value.processedBuffers > 0L)
    }

    @Test
    fun gainAndBassControlsAreBounded() {
        val processor = TenBandEqualizerAudioProcessor()
        processor.setBassBoost(Int.MAX_VALUE)
        processor.setLoudnessGain(Int.MAX_VALUE)
        processor.setBandsMillibels(List(10) { Int.MAX_VALUE })

        processor.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()

        val input = ByteBuffer.allocateDirect(4_096).order(ByteOrder.nativeOrder())
        repeat(2_048) { input.putShort(Short.MAX_VALUE) }
        input.flip()
        processor.queueInput(input)

        val output = processor.output.order(ByteOrder.nativeOrder())
        while (output.remaining() >= 2) {
            val value = output.short.toInt()
            assertTrue(value in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt())
        }
        assertEquals(1_024L, processor.metrics.value.effectFrames)
    }

    @Test
    fun repeatedIdenticalSettingsDoNotResetEffectMetrics() {
        // The equalizer sheet calls the setters from a LaunchedEffect and on
        // every slider event with the same values; an unchanged value must not
        // clear the frame counter that proves the DSP is actually running.
        val processor = TenBandEqualizerAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        processor.flush()
        processor.setBandsMillibels(List(10) { index -> if (index == 5) 900 else 0 })
        processor.setBassBoost(4)
        processor.setLoudnessGain(3)

        val input = ByteBuffer.allocateDirect(480 * 2).order(ByteOrder.nativeOrder())
        repeat(480) { index ->
            input.putShort((sin(2.0 * PI * 1_000.0 * index / 48_000.0) * 8_000.0).toInt().toShort())
        }
        input.flip()
        processor.queueInput(input)
        val framesAfterFirstBuffer = processor.metrics.value.effectFrames
        assertTrue(framesAfterFirstBuffer > 0L)

        processor.setBandsMillibels(List(10) { index -> if (index == 5) 900 else 0 })
        processor.setBassBoost(4)
        processor.setLoudnessGain(3)
        assertEquals(framesAfterFirstBuffer, processor.metrics.value.effectFrames)

        // A real change still restarts the counter.
        processor.setLoudnessGain(4)
        assertEquals(0L, processor.metrics.value.effectFrames)
    }

    @Test
    fun disablingAnAlreadyDisabledSpectrumDoesNotRepublish() {
        val processor = TenBandEqualizerAudioProcessor()
        processor.setSpectrumCaptureEnabled(false)
        val before = processor.pcmSpectrum.value
        processor.setSpectrumCaptureEnabled(false)
        assertTrue(before === processor.pcmSpectrum.value)
    }

    @Test
    fun pcmSpectrumEmitsEnergyWhenCaptureEnabledAndClearsWhenDisabled() {
        val processor = TenBandEqualizerAudioProcessor()
        processor.setSpectrumCaptureEnabled(true)
        processor.configure(AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT))
        processor.flush()

        val input = ByteBuffer.allocateDirect(2_048 * 2).order(ByteOrder.nativeOrder())
        repeat(2_048) { index ->
            val sample = (sin(2.0 * PI * 180.0 * index / 44_100.0) * 16_000.0).toInt()
            input.putShort(sample.toShort())
        }
        input.flip()

        processor.queueInput(input)
        val spectrum = processor.pcmSpectrum.value
        assertEquals(TenBandEqualizerAudioProcessor.SPECTRUM_BAR_COUNT, spectrum.size)
        assertTrue(spectrum.any { it > 0.01f })

        processor.setSpectrumCaptureEnabled(false)
        assertTrue(processor.pcmSpectrum.value.all { it == 0f })
    }

    @Test
    fun approximatePcmEnergyBarsRespondToCoarseLowAndHighToneChanges() {
        fun barsFor(frequencyHz: Int): FloatArray {
            val processor = TenBandEqualizerAudioProcessor()
            processor.setSpectrumCaptureEnabled(true)
            processor.configure(AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT))
            processor.flush()
            val input = ByteBuffer.allocateDirect(2_048 * 2).order(ByteOrder.nativeOrder())
            repeat(2_048) { index ->
                val sample = (sin(2.0 * PI * frequencyHz * index / 44_100.0) * 16_000.0).toInt()
                input.putShort(sample.toShort())
            }
            input.flip()
            processor.queueInput(input)
            return processor.pcmSpectrum.value
        }

        val lowTone = barsFor(180)
        val highTone = barsFor(8_000)
        assertEquals(TenBandEqualizerAudioProcessor.SPECTRUM_BAR_COUNT, lowTone.size)
        assertEquals(TenBandEqualizerAudioProcessor.SPECTRUM_BAR_COUNT, highTone.size)
        assertTrue(lowTone.all(Float::isFinite) && highTone.all(Float::isFinite))
        assertTrue(lowTone.take(11).average() > lowTone.takeLast(9).average())
        assertTrue(highTone.takeLast(9).average() > highTone.take(11).average())
    }
}
