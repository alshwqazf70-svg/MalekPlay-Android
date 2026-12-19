package com.malekplay.player.audio

import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioEffectsControllerTest {
    @Test fun compatibilityVisualizerUsesPcmAndStopsWithoutPlatformCapture() {
        val effects = AudioEffectsController()
        assertSame(effects.pcmSpectrum, effects.waveform)
        effects.startVisualizer()
        effects.stopVisualizer()
        assertTrue(effects.waveform.value.all { it == 0f })
    }
}
