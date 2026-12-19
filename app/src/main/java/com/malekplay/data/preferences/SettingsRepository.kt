package com.malekplay.data.preferences

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.malekplay.core.ui.theme.AppThemeMode
import com.malekplay.domain.model.EqualizerPreset
import com.malekplay.domain.model.GestureAction
import com.malekplay.domain.model.PlayerSettings
import com.malekplay.domain.model.SortMode
import com.malekplay.domain.model.ViewMode
import com.malekplay.player.PlaybackValuePolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.malekPlayDataStore by preferencesDataStore(
    name = "malekplay_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

class SettingsRepository internal constructor(
    private val dataStore: androidx.datastore.core.DataStore<Preferences>
) {
    constructor(context: Context) : this(context.malekPlayDataStore)

    private object Keys {
        val SEEN_NEW_MEDIA_IDS = stringSetPreferencesKey("seen_new_media_ids")
        val NEW_MEDIA_BASELINE_MS = longPreferencesKey("new_media_baseline_ms")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ACCENT = stringPreferencesKey("accent")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val TEXT_COLOR_MODE = stringPreferencesKey("text_color_mode")

        val RESUME = booleanPreferencesKey("resume_playback")
        val DEFAULT_SPEED = floatPreferencesKey("default_speed")
        val SKIP_SECONDS = intPreferencesKey("skip_seconds")
        val AUTOPLAY_NEXT = booleanPreferencesKey("autoplay_next")
        val BACKGROUND_PLAYBACK = booleanPreferencesKey("background_playback")
        val REMEMBER_BRIGHTNESS = booleanPreferencesKey("remember_brightness")
        val PLAYER_BRIGHTNESS = floatPreferencesKey("player_brightness")

        val SUBTITLE_SIZE = intPreferencesKey("subtitle_size_sp")
        val SUBTITLE_COLOR = longPreferencesKey("subtitle_color")
        val SUBTITLE_BACKGROUND = booleanPreferencesKey("subtitle_background")
        val SUBTITLE_PADDING = intPreferencesKey("subtitle_bottom_padding")
        val SUBTITLE_BOLD = booleanPreferencesKey("subtitle_bold")

        val GESTURE_SWIPE_H = stringPreferencesKey("gesture_swipe_h")
        val GESTURE_DOUBLE_TAP = stringPreferencesKey("gesture_double_tap")
        val GESTURE_LONG_PRESS = stringPreferencesKey("gesture_long_press")
        val GESTURE_VERTICAL_L = stringPreferencesKey("gesture_vertical_left")
        val GESTURE_VERTICAL_R = stringPreferencesKey("gesture_vertical_right")
        val GESTURE_DOUBLE_TAP_SECONDS = intPreferencesKey("gesture_double_tap_seconds")
        val GESTURE_QUICK_SWIPE_SEEK = booleanPreferencesKey("gesture_quick_swipe_seek")
        val GESTURE_HOLD_LOCK_SPEED = booleanPreferencesKey("gesture_hold_lock_speed")

        val EQ_PRESET = intPreferencesKey("eq_preset")
        val EQ_BANDS = stringPreferencesKey("eq_bands")
        val BASS_BOOST = intPreferencesKey("bass_boost")
        val VIRTUALIZER = intPreferencesKey("virtualizer")
        val LOUDNESS = intPreferencesKey("loudness_gain_db")

        val SORT_MODE = stringPreferencesKey("sort_mode")
        val SORT_ASCENDING = booleanPreferencesKey("sort_ascending")
        val FOLDERS_FIRST = booleanPreferencesKey("folders_first")
        val MANUAL_SORT_ORDER = stringPreferencesKey("manual_sort_order")
        val VIEW_MODE = stringPreferencesKey("view_mode")

        val REMEMBER_VIDEO_ENHANCEMENT = booleanPreferencesKey("remember_video_enhancement")
        val VIDEO_ENHANCEMENT_ENABLED = booleanPreferencesKey("video_enhancement_enabled")
        val VIDEO_ENHANCEMENT_PROFILE = stringPreferencesKey("video_enhancement_profile")
        val VIDEO_ENHANCEMENT_CUSTOM = booleanPreferencesKey("video_enhancement_custom")
        val VIDEO_ENHANCEMENT_UPSCALING = booleanPreferencesKey("video_enhancement_upscaling")
        val VIDEO_ENHANCEMENT_DENOISE = booleanPreferencesKey("video_enhancement_denoise")
        val VIDEO_ENHANCEMENT_VIBRANCE = booleanPreferencesKey("video_enhancement_vibrance")
        val VIDEO_ENHANCEMENT_SMART_AI = booleanPreferencesKey("video_enhancement_smart_ai")
        val VIDEO_ENHANCEMENT_DETAIL_STRENGTH = floatPreferencesKey("video_enhancement_detail_strength")
        val VIDEO_ENHANCEMENT_DENOISE_STRENGTH = floatPreferencesKey("video_enhancement_denoise_strength")
        val VIDEO_ENHANCEMENT_CONTRAST_BOOST = floatPreferencesKey("video_enhancement_contrast_boost")
        val VIDEO_ENHANCEMENT_VIBRANCE_STRENGTH = floatPreferencesKey("video_enhancement_vibrance_strength")
    }

    val seenNewMediaIds: Flow<Set<String>> = dataStore.data
        .catch { error -> if (error is java.io.IOException) emit(emptyPreferences()) else throw error }
        .map { it[Keys.SEEN_NEW_MEDIA_IDS] ?: emptySet() }

    /** Timestamp captured once, so existing library items are not all labeled new on first launch. */
    val newMediaBaselineMs: Flow<Long> = dataStore.data
        .catch { error -> if (error is java.io.IOException) emit(emptyPreferences()) else throw error }
        .map { it[Keys.NEW_MEDIA_BASELINE_MS] ?: 0L }

    /** Creates the baseline exactly once and keeps it stable across app restarts. */
    suspend fun ensureNewMediaBaseline(): Long {
        var baseline = 0L
        dataStore.edit { prefs ->
            baseline = prefs[Keys.NEW_MEDIA_BASELINE_MS] ?: (System.currentTimeMillis() / 1_000L * 1_000L).also {
                // MediaStore DATE_ADDED has second precision; align the baseline
                // so a file added in the same second is not accidentally missed.
                prefs[Keys.NEW_MEDIA_BASELINE_MS] = it
            }
        }
        return baseline
    }

    suspend fun markNewMediaSeen(mediaId: String, addedAtMs: Long) {
        if (mediaId.isBlank() || addedAtMs <= 0L) return
        dataStore.edit { prefs ->
            val baseline = prefs[Keys.NEW_MEDIA_BASELINE_MS] ?: return@edit
            // Never store acknowledgements for files that predate the first scan.
            if (addedAtMs < baseline) return@edit
            val current = prefs[Keys.SEEN_NEW_MEDIA_IDS] ?: emptySet()
            if (mediaId !in current) prefs[Keys.SEEN_NEW_MEDIA_IDS] = current + mediaId
        }
    }

    val settings: Flow<PlayerSettings> = dataStore.data
        .catch { error ->
            if (error is java.io.IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> preferences.toSettings() }

    suspend fun currentSettings(): PlayerSettings = settings.first()

    suspend fun update(transform: (PlayerSettings) -> PlayerSettings) {
        dataStore.edit { prefs ->
            val next = transform(prefs.toSettings())
            prefs.writeFrom(next)
        }
    }

    suspend fun restore(value: PlayerSettings) = update { value }

    /** Called once on gesture release; the opt-in check and write are atomic. */
    suspend fun rememberPlayerBrightness(value: Float) {
        if (!value.isFinite()) return
        dataStore.edit { prefs ->
            if (prefs[Keys.REMEMBER_BRIGHTNESS] != false) {
                prefs[Keys.PLAYER_BRIGHTNESS] = value.coerceIn(0.05f, 1f)
            }
        }
    }

    // ------------------------------------------------------------ conversions

    private fun Preferences.toSettings(): PlayerSettings = PlayerSettings(
        themeMode = runCatching { AppThemeMode.valueOf(this[Keys.THEME_MODE] ?: "DARK") }
            .getOrDefault(AppThemeMode.SYSTEM),
        accent = this[Keys.ACCENT]?.takeIf { it.isNotBlank() } ?: "amethyst",
        dynamicColor = this[Keys.DYNAMIC_COLOR] ?: false,
        textColorMode = this[Keys.TEXT_COLOR_MODE]?.takeIf { it in setOf("aurora", "white", "black", "gold", "purple", "cyan", "mint", "pink") } ?: "aurora",

        resumePlayback = this[Keys.RESUME] ?: true,
        defaultSpeed = PlaybackValuePolicy.normalizeSpeed(this[Keys.DEFAULT_SPEED] ?: 1f),
        skipSeconds = (this[Keys.SKIP_SECONDS] ?: 10).coerceIn(5, 60),
        autoplayNext = this[Keys.AUTOPLAY_NEXT] ?: true,
        backgroundPlayback = this[Keys.BACKGROUND_PLAYBACK] ?: true,
        rememberBrightness = this[Keys.REMEMBER_BRIGHTNESS] ?: true,
        rememberedBrightness = this[Keys.PLAYER_BRIGHTNESS]
            ?.takeIf { it.isFinite() }?.coerceIn(0.05f, 1f),

        subtitleSizeSp = (this[Keys.SUBTITLE_SIZE] ?: 20).coerceIn(12, 48),
        subtitleColor = this[Keys.SUBTITLE_COLOR] ?: 0xFFFFFFFFL,
        subtitleBackground = this[Keys.SUBTITLE_BACKGROUND] ?: true,
        subtitleBottomPadding = (this[Keys.SUBTITLE_PADDING] ?: 8).coerceIn(0, 40),
        subtitleBold = this[Keys.SUBTITLE_BOLD] ?: false,

        gestureSwipeHorizontal = GestureAction.fromName(
            this[Keys.GESTURE_SWIPE_H], GestureAction.SEEK
        ),
        gestureDoubleTap = GestureAction.fromName(
            this[Keys.GESTURE_DOUBLE_TAP], GestureAction.SEEK
        ),
        gestureLongPress = GestureAction.fromName(
            this[Keys.GESTURE_LONG_PRESS], GestureAction.SPEED_BOOST
        ),
        gestureVerticalLeft = GestureAction.fromName(
            this[Keys.GESTURE_VERTICAL_L], GestureAction.BRIGHTNESS
        ),
        gestureVerticalRight = GestureAction.fromName(
            this[Keys.GESTURE_VERTICAL_R], GestureAction.VOLUME
        ),
        gestureDoubleTapSeekSeconds = (this[Keys.GESTURE_DOUBLE_TAP_SECONDS] ?: 10)
            .takeIf { it in listOf(5, 10, 15, 30) } ?: 10,
        gestureQuickSwipeSeek = this[Keys.GESTURE_QUICK_SWIPE_SEEK] ?: false,
        gestureHoldToLockSpeed = this[Keys.GESTURE_HOLD_LOCK_SPEED] ?: true,

        equalizerPresetIndex = (this[Keys.EQ_PRESET] ?: EqualizerPreset.FLAT.ordinal)
            .coerceIn(0, EqualizerPreset.entries.lastIndex),
        equalizerBands = parseBands(this[Keys.EQ_BANDS]),
        bassBoostStrength = (this[Keys.BASS_BOOST] ?: 0).coerceIn(0, 1000),
        virtualizerStrength = (this[Keys.VIRTUALIZER] ?: 0).coerceIn(0, 1000),
        loudnessGainDb = (this[Keys.LOUDNESS] ?: 0).coerceIn(0, 12),

        sortMode = runCatching { SortMode.valueOf(this[Keys.SORT_MODE] ?: "NEWEST") }
            .getOrDefault(SortMode.NEWEST),
        sortAscending = this[Keys.SORT_ASCENDING] ?: false,
        foldersFirst = this[Keys.FOLDERS_FIRST] ?: true,
        manualSortOrder = this[Keys.MANUAL_SORT_ORDER]?.split("\\n")?.filter { it.isNotBlank() } ?: emptyList(),
        viewMode = runCatching { ViewMode.valueOf(this[Keys.VIEW_MODE] ?: "GRID") }
            .getOrDefault(ViewMode.GRID),

        rememberVideoEnhancement = this[Keys.REMEMBER_VIDEO_ENHANCEMENT] ?: false,
        videoEnhancementEnabled = this[Keys.VIDEO_ENHANCEMENT_ENABLED] ?: false,
        videoEnhancementProfile = this[Keys.VIDEO_ENHANCEMENT_PROFILE]
            ?.takeIf { it in setOf("economy", "balanced", "ultra") } ?: "balanced",
        videoEnhancementCustom = this[Keys.VIDEO_ENHANCEMENT_CUSTOM] ?: false,
        videoEnhancementUpscaling = this[Keys.VIDEO_ENHANCEMENT_UPSCALING] ?: true,
        videoEnhancementDenoise = this[Keys.VIDEO_ENHANCEMENT_DENOISE] ?: true,
        videoEnhancementVibrance = this[Keys.VIDEO_ENHANCEMENT_VIBRANCE] ?: true,
        videoEnhancementSmartAi = this[Keys.VIDEO_ENHANCEMENT_SMART_AI] ?: false,
        videoEnhancementDetailStrength = (this[Keys.VIDEO_ENHANCEMENT_DETAIL_STRENGTH] ?: 0.90f)
            .takeIf { it.isFinite() }?.coerceIn(0f, 1.20f) ?: 0.90f,
        videoEnhancementDenoiseStrength = (this[Keys.VIDEO_ENHANCEMENT_DENOISE_STRENGTH] ?: 0.34f)
            .takeIf { it.isFinite() }?.coerceIn(0f, 0.60f) ?: 0.34f,
        videoEnhancementContrastBoost = (this[Keys.VIDEO_ENHANCEMENT_CONTRAST_BOOST] ?: 0.14f)
            .takeIf { it.isFinite() }?.coerceIn(0f, 0.22f) ?: 0.14f,
        videoEnhancementVibranceStrength = (this[Keys.VIDEO_ENHANCEMENT_VIBRANCE_STRENGTH] ?: 0.08f)
            .takeIf { it.isFinite() }?.coerceIn(0f, 0.35f) ?: 0.08f
    )

    private fun androidx.datastore.preferences.core.MutablePreferences.writeFrom(s: PlayerSettings) {
        this[Keys.THEME_MODE] = s.themeMode.name
        this[Keys.ACCENT] = s.accent
        this[Keys.DYNAMIC_COLOR] = s.dynamicColor
        this[Keys.TEXT_COLOR_MODE] = s.textColorMode.takeIf { it in setOf("aurora", "white", "black", "gold", "purple", "cyan", "mint", "pink") } ?: "aurora"

        this[Keys.RESUME] = s.resumePlayback
        this[Keys.DEFAULT_SPEED] = PlaybackValuePolicy.normalizeSpeed(s.defaultSpeed)
        this[Keys.SKIP_SECONDS] = s.skipSeconds.coerceIn(5, 60)
        this[Keys.AUTOPLAY_NEXT] = s.autoplayNext
        this[Keys.BACKGROUND_PLAYBACK] = s.backgroundPlayback
        this[Keys.REMEMBER_BRIGHTNESS] = s.rememberBrightness
        s.rememberedBrightness?.takeIf { it.isFinite() }?.let {
            this[Keys.PLAYER_BRIGHTNESS] = it.coerceIn(0.05f, 1f)
        } ?: remove(Keys.PLAYER_BRIGHTNESS)

        this[Keys.SUBTITLE_SIZE] = s.subtitleSizeSp.coerceIn(12, 48)
        this[Keys.SUBTITLE_COLOR] = s.subtitleColor
        this[Keys.SUBTITLE_BACKGROUND] = s.subtitleBackground
        this[Keys.SUBTITLE_PADDING] = s.subtitleBottomPadding.coerceIn(0, 40)
        this[Keys.SUBTITLE_BOLD] = s.subtitleBold

        this[Keys.GESTURE_SWIPE_H] = s.gestureSwipeHorizontal.name
        this[Keys.GESTURE_DOUBLE_TAP] = s.gestureDoubleTap.name
        this[Keys.GESTURE_LONG_PRESS] = s.gestureLongPress.name
        this[Keys.GESTURE_VERTICAL_L] = s.gestureVerticalLeft.name
        this[Keys.GESTURE_VERTICAL_R] = s.gestureVerticalRight.name
        this[Keys.GESTURE_DOUBLE_TAP_SECONDS] = s.gestureDoubleTapSeekSeconds
        this[Keys.GESTURE_QUICK_SWIPE_SEEK] = s.gestureQuickSwipeSeek
        this[Keys.GESTURE_HOLD_LOCK_SPEED] = s.gestureHoldToLockSpeed

        this[Keys.EQ_PRESET] = s.equalizerPresetIndex.coerceIn(0, EqualizerPreset.entries.lastIndex)
        this[Keys.EQ_BANDS] = List(10) { index -> s.equalizerBands.getOrNull(index)?.coerceIn(-1200, 1200) ?: 0 }.joinToString(",")
        this[Keys.BASS_BOOST] = s.bassBoostStrength.coerceIn(0, 1000)
        this[Keys.VIRTUALIZER] = s.virtualizerStrength.coerceIn(0, 1000)
        this[Keys.LOUDNESS] = s.loudnessGainDb.coerceIn(0, 12)

        this[Keys.SORT_MODE] = s.sortMode.name
        this[Keys.SORT_ASCENDING] = s.sortAscending
        this[Keys.FOLDERS_FIRST] = s.foldersFirst
        this[Keys.MANUAL_SORT_ORDER] = s.manualSortOrder.distinct().joinToString("\\n")
        this[Keys.VIEW_MODE] = s.viewMode.name

        this[Keys.REMEMBER_VIDEO_ENHANCEMENT] = s.rememberVideoEnhancement
        this[Keys.VIDEO_ENHANCEMENT_ENABLED] = s.videoEnhancementEnabled
        this[Keys.VIDEO_ENHANCEMENT_PROFILE] = s.videoEnhancementProfile
            .takeIf { it in setOf("economy", "balanced", "ultra") } ?: "balanced"
        this[Keys.VIDEO_ENHANCEMENT_CUSTOM] = s.videoEnhancementCustom
        this[Keys.VIDEO_ENHANCEMENT_UPSCALING] = s.videoEnhancementUpscaling
        this[Keys.VIDEO_ENHANCEMENT_DENOISE] = s.videoEnhancementDenoise
        this[Keys.VIDEO_ENHANCEMENT_VIBRANCE] = s.videoEnhancementVibrance
        this[Keys.VIDEO_ENHANCEMENT_SMART_AI] = s.videoEnhancementSmartAi
        this[Keys.VIDEO_ENHANCEMENT_DETAIL_STRENGTH] = s.videoEnhancementDetailStrength.coerceIn(0f, 1.20f)
        this[Keys.VIDEO_ENHANCEMENT_DENOISE_STRENGTH] = s.videoEnhancementDenoiseStrength.coerceIn(0f, 0.60f)
        this[Keys.VIDEO_ENHANCEMENT_CONTRAST_BOOST] = s.videoEnhancementContrastBoost.coerceIn(0f, 0.22f)
        this[Keys.VIDEO_ENHANCEMENT_VIBRANCE_STRENGTH] = s.videoEnhancementVibranceStrength.coerceIn(0f, 0.35f)
    }

    private fun parseBands(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return List(10) { 0 }
        val parsed = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        // Migrate the old five-band preference smoothly into the ten-band DSP.
        if (parsed.size == 5) {
            return List(10) { index ->
                val position = index * 4f / 9f
                val lower = position.toInt()
                val upper = (lower + 1).coerceAtMost(4)
                val fraction = position - lower
                (parsed[lower] * (1f - fraction) + parsed[upper] * fraction)
                    .toInt().coerceIn(-1200, 1200)
            }
        }
        return List(10) { index -> parsed.getOrNull(index)?.coerceIn(-1200, 1200) ?: 0 }
    }
}
