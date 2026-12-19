package com.malekplay.ui.player.video

import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.SurfaceView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.malekplay.domain.model.PlayerSettings

internal fun composeSurfaceSyncEnabled(sdk: Int, isSurfaceView: Boolean, googleSurfaceRouted: Boolean): Boolean =
    sdk == 34 && isSurfaceView && !googleSurfaceRouted

/** Per-composition cache; a replacement PlayerView always receives its own subtitle styling. */
@UnstableApi
internal class PlayerViewUpdateState {
    private var lastView: PlayerView? = null
    private var lastSubtitles: SubtitleView? = null
    private var lastSettings: PlayerSettings? = null
    private var lastStyle: SubtitleStyle? = null
    private var lastSync: Boolean? = null

    /** Returns whether subtitle styling was applied (useful for update regression tests). */
    fun update(
        view: PlayerView, player: Player?, resizeMode: Int, settings: PlayerSettings,
        googleSurfaceRouted: Boolean
    ): Boolean {
        if (lastView !== view) {
            lastView = view
            lastSubtitles = null
            lastSettings = null
            lastStyle = null
            lastSync = null
        }
        // Reassigning the player can interfere with the Google bridge's output routing.
        if (view.player !== player) view.player = player
        if (view.resizeMode != resizeMode) view.resizeMode = resizeMode
        val sync = composeSurfaceSyncEnabled(Build.VERSION.SDK_INT, view.videoSurfaceView is SurfaceView, googleSurfaceRouted)
        if (lastSync != sync) {
            view.setEnableComposeSurfaceSyncWorkaround(sync)
            lastSync = sync
        }
        val subtitles = view.subtitleView ?: return false
        if (lastSubtitles === subtitles && lastSettings === settings) return false
        val style = SubtitleStyle(settings.subtitleSizeSp, settings.subtitleBottomPadding,
            settings.subtitleColorInt, settings.subtitleBackground, settings.subtitleBold)
        lastSettings = settings
        if (lastSubtitles === subtitles && lastStyle == style) return false
        subtitles.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, style.size.toFloat())
        subtitles.setBottomPaddingFraction(style.bottomPadding / 100f)
        subtitles.setStyle(CaptionStyleCompat(
            style.color, if (style.background) Color.BLACK else Color.TRANSPARENT, Color.TRANSPARENT,
            if (style.background) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE,
            Color.BLACK, if (style.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        ))
        lastSubtitles = subtitles
        lastStyle = style
        return true
    }

    fun clear() {
        lastView = null
        lastSubtitles = null
        lastSettings = null
        lastStyle = null
        lastSync = null
    }

    private data class SubtitleStyle(val size: Int, val bottomPadding: Int, val color: Int, val background: Boolean, val bold: Boolean)
}
