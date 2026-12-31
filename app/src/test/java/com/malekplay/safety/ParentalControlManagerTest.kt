package com.malekplay.safety

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ParentalControlManagerTest {

    private lateinit var manager: ParentalControlManager
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("malekplay_family", Context.MODE_PRIVATE)
            .edit().clear().commit()
        manager = ParentalControlManager(context)
    }

    @Test
    fun approvedMediaListIsPersistedAndCopiedSafely() {
        manager.setAllowedMediaIds(setOf("video-1", "song-2", " ", "video-1", "x".repeat(513)))

        assertEquals(setOf("video-1", "song-2"), manager.allowedMediaIds)
        assertTrue(manager.isMediaAllowed("video-1"))
        assertFalse(manager.isMediaAllowed("not-approved"))
        assertFalse(manager.isMediaAllowed("x".repeat(513)))

        val secondInstance = ParentalControlManager(context)
        assertEquals(setOf("video-1", "song-2"), secondInstance.allowedMediaIds)

        val mutableSnapshot = manager.allowedMediaIds.toMutableSet()
        mutableSnapshot.clear()
        assertEquals(setOf("video-1", "song-2"), manager.allowedMediaIds)

        manager.setAllowedMediaIds(setOf("song-3"))
        assertFalse(manager.isMediaAllowed("video-1"))
        assertTrue(manager.isMediaAllowed("song-3"))
    }

    @Test
    fun emptyAllowlistFailsClosed() {
        assertTrue(manager.allowedMediaIds.isEmpty())
        assertFalse(manager.isMediaAllowed("any-media"))
        assertFalse(manager.isMediaAllowed(""))
        assertFalse(manager.isMediaAllowed("content://not-approved"))
    }

    @Test
    fun onlyVerifiedParentPinCanEnableOrDisableKidsMode() {
        manager.setPin("4826")

        assertFalse(manager.enableAfterPin("1111"))
        assertFalse(manager.isEnabled)
        assertTrue(manager.enableAfterPin("4826"))
        assertTrue(manager.isEnabled)
        assertFalse(manager.disableAfterPin("1111"))
        assertTrue(manager.isEnabled)
        assertTrue(manager.disableAfterPin("4826"))
        assertFalse(manager.isEnabled)
    }
    @Test
    fun repeatedWrongPinsTemporarilyBlockEvenTheCorrectPin() {
        manager.setPin("4826")

        repeat(5) {
            assertFalse(manager.verifyPin("1111"))
        }

        assertFalse(manager.verifyPin("4826"))
        assertTrue(manager.remainingLockoutSeconds() > 0)
    }

    @Test fun lockoutProgressesAcrossExpiryAndProcessRecreationAndResetsOnSuccess() {
        manager.setPin("4826")
        val prefs = context.getSharedPreferences("malekplay_family", Context.MODE_PRIVATE)
        listOf(60, 300, 1800, 1800).forEach { seconds ->
            repeat(5) { assertFalse(manager.verifyPin("1111")) }
            manager = ParentalControlManager(context)
            assertTrue(manager.remainingLockoutSeconds() in (seconds - 2)..seconds)
            assertFalse(manager.verifyPin("4826"))
            // Simulate expiry without clearing persisted failure history.
            prefs.edit()
                .putLong("pin_lock_until", System.currentTimeMillis() - 1)
                .putLong("pin_lock_elapsed", 0L)
                .commit()
        }
        assertTrue(manager.verifyPin("4826"))
        assertEquals(0, prefs.getInt("pin_failures", -1))
        repeat(5) { assertFalse(manager.verifyPin("1111")) }
        assertTrue(manager.remainingLockoutSeconds() in 58..60)
    }

    @Test fun legacyExpiredLockoutRetainsFirstThresholdAndHash() {
        manager.setPin("4826")
        val prefs = context.getSharedPreferences("malekplay_family", Context.MODE_PRIVATE)
        val hash = prefs.getString("pin_hash", null)
        val salt = prefs.getString("pin_salt", null)
        prefs.edit().putInt("pin_failures", 0)
            .putLong("pin_lock_until", System.currentTimeMillis() - 1).commit()
        manager = ParentalControlManager(context)
        repeat(5) { assertFalse(manager.verifyPin("1111")) }
        assertTrue(manager.remainingLockoutSeconds() in 298..300)
        assertEquals(hash, prefs.getString("pin_hash", null))
        assertEquals(salt, prefs.getString("pin_salt", null))
    }

    @Test
    fun arabicIndicPinDigitsAreAcceptedConsistently() {
        manager.setPin("٤٨٢٦")

        assertTrue(manager.verifyPin("٤٨٢٦"))
        assertTrue(manager.verifyPin("4826"))
        assertFalse(manager.verifyPin("٤٨٢٧"))
    }

    @Test
    fun changePinRequiresCurrentPinAndUpdatesSecret() {
        manager.setPin("4826")

        assertFalse(manager.changePin("1111", "9517"))
        assertTrue(manager.verifyPin("4826"))

        assertTrue(manager.changePin("4826", "9517"))
        assertFalse(manager.verifyPin("4826"))
        assertTrue(manager.verifyPin("9517"))
    }

    @Test
    fun sessionLimitTracksRemainingTimeAndExtendsAfterPin() {
        manager.setPin("4826")
        manager.setSessionLimitMinutes(30)
        assertTrue(manager.enableAfterPin("4826"))

        assertFalse(manager.isSessionExpired())
        assertTrue(manager.remainingSessionSeconds() in 1..1800)

        assertFalse(manager.extendSessionAfterPin("1111", 15))
        assertTrue(manager.extendSessionAfterPin("4826", 15))
        assertEquals(15, manager.sessionLimitMinutes)
        assertFalse(manager.isSessionExpired())
    }

}
