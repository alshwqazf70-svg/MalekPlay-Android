package com.malekplay.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryBrightnessTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun withStore(block: suspend (SettingsRepository) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "settings.preferences_pb")
        }
        try { block(SettingsRepository(store)) }
        finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun savedGestureSurvivesRepositoryAndDataStoreRecreation() = runBlocking {
        withStore { repo ->
            assertNull(repo.currentSettings().rememberedBrightness)
            repo.rememberPlayerBrightness(0.73f)
        }
        withStore { repo ->
            assertEquals(0.73f, repo.currentSettings().rememberedBrightness!!, 0f)
            repo.update { it.copy(skipSeconds = 15) }
            assertEquals(0.73f, repo.currentSettings().rememberedBrightness!!, 0f)
        }
    }

    @Test fun disabledRememberDoesNotOverwriteSavedBrightness() = runBlocking {
        withStore { repo ->
            repo.rememberPlayerBrightness(0.6f)
            repo.update { it.copy(rememberBrightness = false) }
            repo.rememberPlayerBrightness(0.9f)
            assertFalse(repo.currentSettings().rememberBrightness)
            assertEquals(0.6f, repo.currentSettings().rememberedBrightness!!, 0f)
            repo.update { it.copy(rememberBrightness = true) }
            assertEquals(0.6f, repo.currentSettings().rememberedBrightness!!, 0f)
        }
    }

    @Test fun gestureWritesClampAndRejectNonFiniteValues() = runBlocking {
        withStore { repo ->
            repo.rememberPlayerBrightness(-3f)
            assertEquals(0.05f, repo.currentSettings().rememberedBrightness!!, 0f)
            repo.rememberPlayerBrightness(8f)
            assertEquals(1f, repo.currentSettings().rememberedBrightness!!, 0f)
            listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach {
                repo.rememberPlayerBrightness(it)
                assertEquals(1f, repo.currentSettings().rememberedBrightness!!, 0f)
            }
        }
    }

    @Test fun malformedStoredFloatsCannotReachTheWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "settings.preferences_pb")
        }
        val repo = SettingsRepository(store)
        try {
            val key = floatPreferencesKey("player_brightness")
            store.edit { it[key] = Float.NaN }
            assertNull(repo.currentSettings().rememberedBrightness)
            store.edit { it[key] = -1f }
            assertEquals(0.05f, repo.currentSettings().rememberedBrightness!!, 0f)
            store.edit { it[key] = 2f }
            assertEquals(1f, repo.currentSettings().rememberedBrightness!!, 0f)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
