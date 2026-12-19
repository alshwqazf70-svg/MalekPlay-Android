package com.malekplay.player.audio

import android.media.audiofx.Virtualizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioEffect

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AudioEffectsLifecycleTest {
    @Test
    @Config(shadows = [FailingVirtualizerShadow::class])
    fun failedConfigurationReleasesTheUnassignedNativeEffect() {
        val effects = AudioEffectsController()
        try {
            effects.attach(7)
            assertTrue(effects.available.value) // Software DSP still works.
            assertFalse(effects.virtualizerSupported.value)
            assertTrue(ShadowAudioEffect.getAudioEffects().isEmpty())
        } finally {
            effects.release()
        }
    }

    @Test
    fun replacingAndReleasingSessionsDoesNotAccumulateEffects() {
        val effects = AudioEffectsController()
        try {
            effects.attach(7)
            assertEquals(1, ShadowAudioEffect.getAudioEffects().size)
            effects.attach(7)
            assertEquals(1, ShadowAudioEffect.getAudioEffects().size)
            effects.attach(8)
            assertEquals(1, ShadowAudioEffect.getAudioEffects().size)
            effects.attach(0)
            assertTrue(ShadowAudioEffect.getAudioEffects().isEmpty())
            assertFalse(effects.available.value)
            effects.attach(9)
            effects.release()
            effects.release()
            assertTrue(ShadowAudioEffect.getAudioEffects().isEmpty())
            assertFalse(effects.available.value)
            assertTrue(effects.pcmSpectrum.value.all { it == 0f })
        } finally {
            effects.release()
        }
    }

    @Implements(Virtualizer::class)
    class FailingVirtualizerShadow : ShadowAudioEffect() {
        @Implementation
        protected fun getStrengthSupported(): Boolean = throw IllegalStateException("Configuration failed")
    }
}
