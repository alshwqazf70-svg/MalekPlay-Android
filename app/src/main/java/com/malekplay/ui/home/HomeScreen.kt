package com.malekplay.ui.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.annotation.StringRes
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.malekplay.R
import com.malekplay.core.ui.theme.MalekPlayGradients
import com.malekplay.core.ui.theme.contrastingOnColor
import com.malekplay.core.ui.theme.tintedSurface
import com.malekplay.core.ui.util.formatDuration
import com.malekplay.domain.model.LibraryItem
import com.malekplay.domain.model.MediaItem
import com.malekplay.ui.components.MediaThumbnail
import com.malekplay.ui.library.LibraryViewModel
import kotlinx.coroutines.delay

private val CardShape = RoundedCornerShape(24.dp)

/**
 * How long a cold start may look empty before the home screen claims the
 * library is empty. Room and the MediaStore scan publish asynchronously, so an
 * immediate "no videos" card is usually a lie.
 */
private const val HOME_EMPTY_SETTLE_MS = 700L

@Composable
private fun rememberGlassBrush(): Brush {
    val onSurface = MaterialTheme.colorScheme.onSurface
    return remember(onSurface) {
        Brush.verticalGradient(
            colors = listOf(
                onSurface.copy(alpha = 0.075f),
                onSurface.copy(alpha = 0.025f)
            )
        )
    }
}

@Composable
private fun rememberGlassBorder(): Brush {
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outlineVariant
    val secondary = MaterialTheme.colorScheme.secondary
    return remember(primary, outline, secondary) {
        Brush.linearGradient(
            colors = listOf(
                primary.copy(alpha = 0.52f),
                outline.copy(alpha = 0.55f),
                secondary.copy(alpha = 0.28f)
            )
        )
    }
}

internal data class HomeAction(
    val title: String,
    val icon: ImageVector,
    val onClick: () -> Unit
)

internal const val HOME_GROUP_SCREEN_MIRROR_TITLE = "الشاشة الجماعية"

internal fun buildHomeConnectionSharingActions(
    ultraShareLabel: String,
    computerLabel: String,
    castLabel: String,
    groupMirrorLabel: String = HOME_GROUP_SCREEN_MIRROR_TITLE,
    onOpenUltraShare: (() -> Unit)?,
    onOpenNetwork: (() -> Unit)?,
    onOpenGroupScreenMirror: (() -> Unit)?
): List<HomeAction> {
    if (onOpenNetwork == null || onOpenUltraShare == null) return emptyList()
    val mirrorAction = onOpenGroupScreenMirror ?: onOpenUltraShare
    return listOf(
        HomeAction(ultraShareLabel, Icons.Filled.PlayArrow, onOpenUltraShare),
        HomeAction(computerLabel, Icons.Filled.Folder, onOpenNetwork),
        HomeAction(castLabel, Icons.Filled.Tv, onOpenNetwork),
        HomeAction(groupMirrorLabel, Icons.Filled.Cast, mirrorAction)
    )
}

@Composable
fun HomeScreen(
    onOpenMedia: (MediaItem) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLibrary: () -> Unit,
    contentPadding: PaddingValues,
    onOpenMovies: (() -> Unit)? = null,
    onOpenSeries: (() -> Unit)? = null,
    onOpenMusic: (() -> Unit)? = null,
    onOpenFavourites: (() -> Unit)? = null,
    onOpenPlaylists: (() -> Unit)? = null,
    onOpenNetwork: (() -> Unit)? = null,
    onOpenUltraShare: (() -> Unit)? = null,
    onOpenGroupScreenMirror: (() -> Unit)? = null,
    viewModel: LibraryViewModel = hiltViewModel()
) {
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    val continueWatching by viewModel.continueWatching.collectAsStateWithLifecycle()
    val videos by viewModel.videos.collectAsStateWithLifecycle()
    val audio by viewModel.audio.collectAsStateWithLifecycle()
    // The whole-library flow used to be observed only to answer "is the library
    // empty?"; for a large index that materialises every row on the home screen
    // for one boolean, so the aggregate counters answer it instead.
    val libraryIsEmpty = stats.videoCount == 0 && stats.audioCount == 0
    // A cold start briefly sees empty flows; claiming "your library is empty"
    // during that window is wrong, so the empty card waits for the settle delay.
    var dataSettled by remember { mutableStateOf(false) }
    LaunchedEffect(libraryIsEmpty, videos.isEmpty(), audio.isEmpty()) {
        dataSettled = false
        if (libraryIsEmpty && videos.isEmpty() && audio.isEmpty()) {
            delay(HOME_EMPTY_SETTLE_MS)
        }
        dataSettled = true
    }
    val moviesLabel = stringResource(R.string.nav_movies)
    val seriesLabel = stringResource(R.string.nav_series)
    val libraryLabel = stringResource(R.string.nav_local)
    val musicLabel = stringResource(R.string.nav_music)
    val favouritesLabel = stringResource(R.string.nav_favourites)
    val playlistsLabel = stringResource(R.string.nav_playlists)
    // The lambda parameters are recreated by the caller on every recomposition of
    // the navigation host, so keying the cache on them re-built the list constantly
    // and made every ActionRail item recompose. Key it on the data instead and read
    // the callbacks through rememberUpdatedState.
    val currentOnOpenMovies by rememberUpdatedState(onOpenMovies)
    val currentOnOpenSeries by rememberUpdatedState(onOpenSeries)
    val currentOnOpenLibrary by rememberUpdatedState(onOpenLibrary)
    val currentOnOpenMusic by rememberUpdatedState(onOpenMusic)
    val currentOnOpenFavourites by rememberUpdatedState(onOpenFavourites)
    val currentOnOpenPlaylists by rememberUpdatedState(onOpenPlaylists)
    val actions = remember(
        moviesLabel, seriesLabel, libraryLabel, musicLabel, favouritesLabel, playlistsLabel
    ) {
        buildList {
            currentOnOpenMovies?.let { add(HomeAction(moviesLabel, Icons.Filled.Movie, it)) }
            currentOnOpenSeries?.let { add(HomeAction(seriesLabel, Icons.Filled.Tv, it)) }
            add(HomeAction(libraryLabel, Icons.Filled.Folder) { currentOnOpenLibrary() })
            currentOnOpenMusic?.let { add(HomeAction(musicLabel, Icons.Filled.MusicNote, it)) }
            currentOnOpenFavourites?.let { add(HomeAction(favouritesLabel, Icons.Filled.Favorite, it)) }
            currentOnOpenPlaylists?.let { add(HomeAction(playlistsLabel, Icons.Filled.PlaylistPlay, it)) }
        }
    }
    val networkTitle = stringResource(R.string.home_connection_sharing)
    val networkSubtitle = stringResource(R.string.home_connection_sharing_summary)
    val ultraShareLabel = stringResource(R.string.home_send_receive)
    val computerLabel = stringResource(R.string.home_connect_computer)
    val castLabel = stringResource(R.string.home_cast_to_tv)
    // Shelf decisions live in one tested policy instead of four inline
    // firstOrNull/take calls that could disagree with each other.
    // One cohesive derivation keeps the rails, the hero and the counters from
    // drifting apart: they are all computed from the same inputs in one place.
    // Keyed on the counters that are actually read, not on the whole stats
    // object: stats is a data class that will equal-compare on every library
    // change, and keying on it rebuilt the shelf for fields it never used.
    val videoCount = stats.videoCount
    val audioCountStat = stats.audioCount
    val shelf = remember(continueWatching, videos, audio, videoCount, audioCountStat, libraryIsEmpty, dataSettled) {
        HomeShelfPolicy.buildShelf(
            continueWatching = continueWatching,
            videos = videos,
            audioRows = audio.size,
            videoCount = videoCount,
            audioCount = audioCountStat,
            libraryIsEmpty = libraryIsEmpty,
            dataSettled = dataSettled
        )
    }
    val featured = shelf.heroItem
    val featuredIsResume = shelf.heroIsResume
    val resumeRail = shelf.continueWatching
    val recentRail = shelf.recentItems
    val recentEmptyState = shelf.recentEmptyState
    val recentVideoCount = shelf.videoCountForSubtitle
    val showAudioSection = shelf.showAudioSection
    val audioCount = shelf.audioCountForSubtitle

    val currentOnOpenUltraShare by rememberUpdatedState(onOpenUltraShare)
    val currentOnOpenNetwork by rememberUpdatedState(onOpenNetwork)
    val currentOnOpenGroupScreenMirror by rememberUpdatedState(onOpenGroupScreenMirror)
    val networkActions = remember(
        ultraShareLabel, computerLabel, castLabel,
        currentOnOpenUltraShare, currentOnOpenNetwork, currentOnOpenGroupScreenMirror
    ) {
        buildHomeConnectionSharingActions(
            ultraShareLabel = ultraShareLabel,
            computerLabel = computerLabel,
            castLabel = castLabel,
            onOpenUltraShare = currentOnOpenUltraShare,
            onOpenNetwork = currentOnOpenNetwork,
            onOpenGroupScreenMirror = currentOnOpenGroupScreenMirror
        )
    }

    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    // Brushes are remembered so scrolling does not rebuild gradients per frame.
    val topGlow = remember(primary) {
        Brush.radialGradient(colors = listOf(primary.copy(alpha = 0.22f), Color.Transparent))
    }
    val bottomGlow = remember(tertiary) {
        Brush.radialGradient(colors = listOf(tertiary.copy(alpha = 0.14f), Color.Transparent))
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Ambient accent lights give cinematic depth responsive to the user's chosen theme.
        // They are decoration only, so they must never consume a touch that belongs to the list.
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 104.dp, y = (-72).dp)
                .size(320.dp)
                .background(topGlow, CircleShape)
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(x = (-120).dp, y = 100.dp)
                .size(300.dp)
                .background(bottomGlow, CircleShape)
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            contentPadding = PaddingValues(top = 10.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            item(key = "header") {
                HomeHeader(
                    onOpenSettings = onOpenSettings,
                    onOpenLibrary = onOpenLibrary
                )
            }

            item(key = "hero") {
                // `visible = true` is a constant, so this transition never ran and
                // simply added a recomposition wrapper. A mutable transition state
                // produces the intended one-shot entrance on first composition.
                val heroVisibleState = remember {
                    MutableTransitionState(false).apply { targetState = true }
                }
                AnimatedVisibility(
                    visibleState = heroVisibleState,
                    enter = fadeIn(animationSpec = tween(420)) +
                        slideInVertically(
                            animationSpec = tween(420, easing = FastOutSlowInEasing),
                            initialOffsetY = { height -> height / 10 }
                        ),
                    label = "home-hero-enter"
                ) {
                    HeroCard(
                        item = featured,
                        isResume = featuredIsResume,
                        videoCount = stats.videoCount,
                        audioCount = stats.audioCount,
                        onOpenMedia = onOpenMedia,
                        onOpenLibrary = onOpenLibrary
                    )
                }
            }

            item(key = "quick-actions") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeading(
                        title = stringResource(R.string.nav_local),
                        subtitle = stringResource(R.string.home_library_tagline),
                        modifier = Modifier.padding(horizontal = 18.dp)
                    )
                    ActionRail(actions)
                }
            }

            if (onOpenNetwork != null && onOpenUltraShare != null) {
                item(key = "connection-sharing") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionHeading(
                            title = networkTitle,
                            subtitle = networkSubtitle,
                            modifier = Modifier.padding(horizontal = 18.dp)
                        )
                        ActionRail(networkActions)
                    }
                }
            }

            if (resumeRail.isNotEmpty()) {
                item(key = "continue-heading") {
                    SectionHeading(
                        title = stringResource(R.string.home_continue_watching),
                        subtitle = stringResource(R.string.home_stat_videos, resumeRail.size),
                        modifier = Modifier.padding(horizontal = 18.dp)
                    )
                }
                item(key = "continue-rail") {
                    MediaRail(
                        items = resumeRail,
                        onOpenMedia = onOpenMedia,
                        showProgress = true,
                        portrait = false
                    )
                }
            }

            item(key = "recent-heading") {
                SectionHeading(
                    title = stringResource(R.string.home_recent_videos),
                    subtitle = stringResource(R.string.home_stat_videos, recentVideoCount),
                    modifier = Modifier.padding(horizontal = 18.dp)
                )
            }
            when (recentEmptyState) {
                HomeShelfPolicy.RecentEmptyState.NONE ->
                    item(key = "recent-rail") {
                        MediaRail(
                            items = recentRail,
                            onOpenMedia = onOpenMedia,
                            showProgress = false,
                            portrait = true
                        )
                    }
                HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY ->
                    item(key = "empty-library") { EmptyLibrary(onOpenLibrary) }
                HomeShelfPolicy.RecentEmptyState.EMPTY_LIBRARY_HAS_VIDEO ->
                    item(key = "empty-recent-single-video") {
                        EmptyRailNote(
                            icon = Icons.Filled.Movie,
                            titleRes = R.string.home_recent_only_hero_title,
                            bodyRes = R.string.home_recent_only_hero_body
                        )
                    }
                HomeShelfPolicy.RecentEmptyState.EMPTY_VIDEOS ->
                    item(key = "empty-videos") { EmptyVideos() }
            }

            if (showAudioSection) {
                item(key = "audio-heading") {
                    SectionHeading(
                        title = stringResource(R.string.nav_music),
                        subtitle = stringResource(R.string.home_stat_audio, audioCount),
                        modifier = Modifier.padding(horizontal = 18.dp)
                    )
                }
                item(key = "audio-panel") {
                    AudioPanel(
                        count = audioCount,
                        onClick = onOpenMusic ?: onOpenLibrary
                    )
                }
            }

            item(key = "footer") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(26.dp).height(2.dp).background(primary.copy(alpha = 0.55f), CircleShape))
                    Text(
                        text = stringResource(R.string.home_library_tagline),
                        modifier = Modifier.padding(horizontal = 10.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall
                    )
                    Box(Modifier.width(26.dp).height(2.dp).background(primary.copy(alpha = 0.55f), CircleShape))
                }
            }
        }
    }
}

@Composable
private fun HomeHeader(
    onOpenSettings: () -> Unit,
    onOpenLibrary: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val isDarkCanvas = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .shadow(
                    elevation = 18.dp,
                    shape = CircleShape,
                    ambientColor = primary.copy(alpha = 0.36f),
                    spotColor = primary.copy(alpha = 0.22f)
                )
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.dp, rememberGlassBorder(), CircleShape)
        ) {
            Image(
                painter = painterResource(R.drawable.ic_malekplay_logo),
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
            )
        }

        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            // Keep the Latin brand name in LTR order even when the app UI is Arabic/RTL.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontWeight = FontWeight.ExtraBold,
                        brush = MalekPlayGradients.textBrush(isDarkCanvas)
                    ),
                    maxLines = 1
                )
            }
            Text(
                text = stringResource(R.string.home_library_tagline),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        GlassIconButton(
            icon = Icons.Filled.Folder,
            label = stringResource(R.string.nav_local),
            onClick = onOpenLibrary
        )
        Spacer(Modifier.width(8.dp))
        GlassIconButton(
            icon = Icons.Filled.Settings,
            label = stringResource(R.string.settings_title),
            onClick = onOpenSettings
        )
    }
}

@Composable
private fun GlassIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .size(44.dp)
            .shadow(8.dp, CircleShape, ambientColor = primary.copy(alpha = 0.16f))
            .clip(CircleShape)
            .background(rememberGlassBrush())
            .border(1.dp, rememberGlassBorder(), CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun HeroCard(
    item: LibraryItem?,
    isResume: Boolean,
    videoCount: Int,
    audioCount: Int,
    onOpenMedia: (MediaItem) -> Unit,
    onOpenLibrary: () -> Unit
) {
    val shape = RoundedCornerShape(28.dp)
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(330.dp)
            .shadow(
                elevation = 26.dp,
                shape = shape,
                ambientColor = primary.copy(alpha = 0.28f),
                spotColor = primary.copy(alpha = 0.18f)
            )
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        MaterialTheme.colorScheme.background
                    )
                )
            )
            .border(1.dp, rememberGlassBorder(), shape)
    ) {
        if (item != null) {
            MediaThumbnail(
                media = item.media,
                modifier = Modifier.fillMaxSize(),
                cornerRadius = 0.dp,
                contentScale = ContentScale.Crop
            )
        } else {
            Image(
                painter = painterResource(R.drawable.ic_malekplay_logo),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
                    .size(190.dp),
                contentScale = ContentScale.Fit
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            Color(0xF50A0710),
                            Color(0xD90A0710),
                            Color(0x550A0710),
                            Color(0x180A0710)
                        )
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0x30000000),
                            Color(0x28000000),
                            Color(0xEB08070D)
                        )
                    )
                )
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(18.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.42f))
                .border(1.dp, Color.White.copy(alpha = 0.17f), CircleShape)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .background(primary, CircleShape)
            )
            Text(
                text = if (isResume) {
                    stringResource(R.string.home_continue_watching)
                } else {
                    stringResource(R.string.home_hero_title)
                },
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 19.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = item?.media?.displayTitle ?: stringResource(R.string.home_hero_title),
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (isResume) {
                    stringResource(R.string.home_continue_watching)
                } else {
                    stringResource(R.string.home_hero_subtitle)
                },
                color = Color.White.copy(alpha = 0.82f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NeonButton(
                    text = if (item != null) {
                        stringResource(R.string.home_continue_watching)
                    } else {
                        stringResource(R.string.home_open_library)
                    },
                    icon = Icons.Filled.PlayArrow,
                    onClick = {
                        if (item != null) onOpenMedia(item.media) else onOpenLibrary()
                    }
                )
                StatPill(
                    icon = Icons.Filled.Movie,
                    value = videoCount.toString()
                )
                StatPill(
                    icon = Icons.Filled.MusicNote,
                    value = audioCount.toString()
                )
            }

            if (item != null && isResume && item.fraction > 0f) {
                NeonProgress(
                    progress = item.fraction,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun NeonButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val deepStop = tintedSurface(primary, Color.Black, 0.28f)
    val ink = contrastingOnColor(primary)
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(
                Brush.horizontalGradient(
                    colors = listOf(deepStop, primary, secondary)
                )
            )
            .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        Text(
            text = text,
            color = ink,
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1
        )
    }
}

@Composable
private fun StatPill(
    icon: ImageVector,
    value: String
) {
    val accentGlow = tintedSurface(MaterialTheme.colorScheme.primary, Color.White, 0.65f)
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.42f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(icon, contentDescription = null, tint = accentGlow, modifier = Modifier.size(14.dp))
        Text(value, color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SectionHeading(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Box(
            modifier = Modifier
                .width(38.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(primary, secondary.copy(alpha = 0.25f))
                    )
                )
        )
    }
}

@Composable
private fun ActionRail(actions: List<HomeAction>) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Two actions can share a label (the connection-sharing rail maps both
        // "computer" and "cast" to the same destination). Using the title as the
        // LazyRow key therefore produced duplicate keys, which breaks item
        // identity and reuses the wrong composable slot. Key by title+position.
        itemsIndexed(
            items = actions,
            key = { index, action -> "home-action-$index-${action.title}" }
        ) { _, action ->
            ActionTile(action = action)
        }
    }
}

@Composable
private fun ActionTile(action: HomeAction) {
    val shape = RoundedCornerShape(19.dp)
    val primary = MaterialTheme.colorScheme.primary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val onPrimaryContainer = MaterialTheme.colorScheme.onPrimaryContainer
    Column(
        modifier = Modifier
            .widthIn(min = 102.dp, max = 132.dp)
            .height(108.dp)
            .shadow(10.dp, shape, ambientColor = primary.copy(alpha = 0.14f))
            .clip(shape)
            .background(rememberGlassBrush())
            .border(1.dp, rememberGlassBorder(), shape)
            .clickable(role = Role.Button, onClick = action.onClick)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(primary.copy(alpha = 0.30f), primaryContainer.copy(alpha = 0.55f))
                    )
                )
                .border(1.dp, primary.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = action.icon,
                contentDescription = action.title,
                tint = onPrimaryContainer,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(Modifier.height(9.dp))
        Text(
            text = action.title,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MediaRail(
    items: List<LibraryItem>,
    onOpenMedia: (MediaItem) -> Unit,
    showProgress: Boolean,
    portrait: Boolean
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(items, key = { it.media.id }) { item ->
            MediaPosterCard(
                item = item,
                portrait = portrait,
                showProgress = showProgress,
                onClick = { onOpenMedia(item.media) }
            )
        }
    }
}

@Composable
private fun MediaPosterCard(
    item: LibraryItem,
    portrait: Boolean,
    showProgress: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(19.dp)
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .width(if (portrait) 148.dp else 224.dp)
            .shadow(8.dp, shape, ambientColor = primary.copy(alpha = 0.14f))
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), shape)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Box {
            MediaThumbnail(
                media = item.media,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (portrait) 0.76f else 16f / 9f),
                cornerRadius = 0.dp,
                contentScale = ContentScale.Crop
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(42.dp)
                    .shadow(8.dp, CircleShape, ambientColor = primary.copy(alpha = 0.28f))
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.54f))
                    .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(25.dp)
                )
            }
            if (showProgress && item.fraction > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(5.dp)
                        .background(Color.White.copy(alpha = 0.24f))
                ) {
                    NeonProgress(item.fraction, Modifier.fillMaxSize())
                }
            }
        }

        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = item.media.displayTitle,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = formatDuration(item.media.durationMs),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
            if (showProgress && item.fraction > 0f) {
                Text(
                    text = stringResource(R.string.home_continue_watching),
                    color = primary,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun NeonProgress(
    progress: Float,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val deepStop = tintedSurface(primary, Color.Black, 0.25f)
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
        label = "media-progress"
    )
    Box(
        modifier = modifier
            .height(5.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(animatedProgress)
                .fillMaxHeight()
                .shadow(7.dp, CircleShape, ambientColor = primary, spotColor = primary)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(deepStop, primary, secondary)
                    )
                )
        )
    }
}

/**
 * A neutral note for an empty rail whose reason is "there is nothing else to
 * show", as opposed to an empty library.
 */
@Composable
private fun EmptyRailNote(
    icon: ImageVector,
    @StringRes titleRes: Int,
    @StringRes bodyRes: Int
) {
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(rememberGlassBrush())
            .border(1.dp, rememberGlassBorder(), shape)
            .padding(horizontal = 22.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(26.dp)
        )
        Text(
            text = stringResource(titleRes),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(bodyRes),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun EmptyVideos() {
    val shape = RoundedCornerShape(22.dp)
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(rememberGlassBrush())
            .border(1.dp, rememberGlassBorder(), shape)
            .padding(horizontal = 22.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.Movie,
            contentDescription = null,
            tint = primary,
            modifier = Modifier.size(30.dp)
        )
        Text(
            text = stringResource(R.string.home_empty_videos_title),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(R.string.home_empty_videos_body),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun EmptyLibrary(onOpenLibrary: () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(rememberGlassBrush())
            .border(1.dp, rememberGlassBorder(), shape)
            .clickable(role = Role.Button, onClick = onOpenLibrary)
            .padding(horizontal = 22.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f))
                .border(1.dp, primary.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(26.dp)
            )
        }
        Text(
            text = stringResource(R.string.lib_empty_title),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = stringResource(R.string.lib_empty_body),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(R.string.home_open_library),
            color = primary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun AudioPanel(
    count: Int,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(22.dp)
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .shadow(12.dp, shape, ambientColor = primary.copy(alpha = 0.16f))
            .clip(shape)
            .background(
                Brush.horizontalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.background
                    )
                )
            )
            .border(1.dp, rememberGlassBorder(), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(17.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(primary.copy(alpha = 0.20f))
                .border(1.dp, primary.copy(alpha = 0.40f), RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.QueueMusic,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(28.dp)
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 13.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = stringResource(R.string.nav_music),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.home_stat_audio, count),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            listOf(12.dp, 24.dp, 17.dp, 31.dp, 20.dp, 27.dp, 13.dp).forEachIndexed { index, barHeight ->
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(barHeight)
                        .clip(CircleShape)
                        .background(
                            if (index % 2 == 0) secondary
                            else primary.copy(alpha = 0.68f)
                        )
                )
            }
        }
    }
}
