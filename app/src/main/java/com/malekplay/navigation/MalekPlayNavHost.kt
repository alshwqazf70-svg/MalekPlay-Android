package com.malekplay.navigation

import androidx.media3.common.util.UnstableApi

import android.net.Uri
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.DisposableEffect
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import com.malekplay.ui.library.LibraryViewModel
import com.malekplay.ui.player.PlayerViewModel
import com.malekplay.ui.player.components.MiniPlayerDock
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.malekplay.core.ui.util.stringResourceByName
import com.malekplay.domain.model.MediaItem
import com.malekplay.ui.home.HomeScreen
import com.malekplay.ui.videos.VideoCategoryScreen
import com.malekplay.ui.local.LocalScreen
import com.malekplay.ui.vault.PrivateVaultScreen
import com.malekplay.ui.music.MusicScreen
import com.malekplay.ui.network.NetworkScreen
import com.malekplay.ui.network.UltraShareExperienceScreen
import com.malekplay.ui.player.audio.AudioPlayerScreen
import com.malekplay.ui.player.video.VideoPlayerScreen
import com.malekplay.ui.playlists.PlaylistScreen
import com.malekplay.ui.profile.ProfileScreen
import com.malekplay.ui.settings.SettingsScreen
import com.malekplay.ui.library.LocalFolderScreen
import com.malekplay.ui.favorites.FavouritesScreen
import com.malekplay.ui.playlists.PlaylistLibraryScreen
import com.malekplay.ui.kids.KidsModeScreen
import com.malekplay.safety.ParentalControlManager

private const val ANIM_MS = 260

// المسارات السفلية
private val BOTTOM_DESTINATIONS = listOf(
    TopLevelDestination.HOME,
    TopLevelDestination.MOVIES,
    TopLevelDestination.SERIES,
    TopLevelDestination.MUSIC,
    TopLevelDestination.LOCAL,
    TopLevelDestination.ULTRA_SHARE
)

@UnstableApi
@Composable
fun MalekPlayNavHost(
    externalUri: Uri? = null,
    externalUriGeneration: Long = 0L,
    navController: NavHostController = rememberNavController()
) {
    val context = LocalContext.current
    val libraryViewModel: LibraryViewModel = hiltViewModel()
    val mediaStoreObserver = remember(context, libraryViewModel) {
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                libraryViewModel.refreshAfterMediaStoreChange()
            }
        }
    }
    DisposableEffect(context, mediaStoreObserver) {
        val resolver = context.contentResolver
        resolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaStoreObserver
        )
        resolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaStoreObserver
        )
        onDispose { resolver.unregisterContentObserver(mediaStoreObserver) }
    }
    val openMedia: (MediaItem) -> Unit = { item ->
        navController.openMedia(item)
    }
    val parentalControl = remember(context) { ParentalControlManager(context) }

    // New ACTION_VIEW intents arrive while the Activity stays alive (onNewIntent).
    // Navigate to the handed-over media instead of recreating the Activity.
    LaunchedEffect(externalUriGeneration) {
        if (externalUriGeneration <= 0L) return@LaunchedEffect
        val uri = externalUri ?: return@LaunchedEffect
        if (!parentalControl.isEnabled) {
            navController.navigate(Screen.VideoPlayer.create(uri.toString())) {
                launchSingleTop = true
            }
        }
    }
    
    // متغير لحفظ الملفات القادمة من تطبيقات أخرى
    var pendingTransferUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var pendingGroupScreenMirrorEntry by remember { mutableStateOf(false) }
    val openTransferForUris: (List<Uri>) -> Unit = { uris ->
        pendingGroupScreenMirrorEntry = false
        pendingTransferUris = uris.distinct()
        if (pendingTransferUris.isNotEmpty()) navController.navigate(Screen.UltraShare.route)
    }
    val openTransferForMedia: (MediaItem) -> Unit = { media ->
        openTransferForUris(listOf(media.uri))
    }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    LaunchedEffect(currentRoute, parentalControl.isEnabled) {
        val safePlayerRoute = currentRoute == Screen.VideoPlayer.route ||
            currentRoute == Screen.AudioPlayer.route
        if (parentalControl.isEnabled && currentRoute != Screen.KidsMode.route && !safePlayerRoute) {
            navController.navigate(Screen.KidsMode.route) { launchSingleTop = true }
        }
    }
    
    // إخفاء الشريط السفلي في شاشات المشغل والإرسال والاستقبال
    val showBottomBar = BOTTOM_DESTINATIONS.any { it.screen.route == currentRoute }

    val playerViewModel: PlayerViewModel = hiltViewModel()
    val playerController by playerViewModel.controller.collectAsStateWithLifecycle()
    val miniCurrentItemId by playerViewModel.currentItemId.collectAsStateWithLifecycle()
    val miniIsPlaying by playerViewModel.isPlaying.collectAsStateWithLifecycle()
    val miniPositionMs by playerViewModel.positionMs.collectAsStateWithLifecycle()
    val miniDurationMs by playerViewModel.durationMs.collectAsStateWithLifecycle()
    val miniCurrentIndex by playerViewModel.currentIndex.collectAsStateWithLifecycle()
    val miniQueueSize by playerViewModel.queueSize.collectAsStateWithLifecycle()

    val activeMedia3Item = playerController?.currentMediaItem
    val resolvedMediaId = miniCurrentItemId ?: activeMedia3Item?.mediaId
    var miniDomainMedia by remember { mutableStateOf<MediaItem?>(null) }
    LaunchedEffect(resolvedMediaId) {
        miniDomainMedia = resolvedMediaId?.let { id -> playerViewModel.loadMedia(id) }
    }

    val hideMiniPlayer = currentRoute == Screen.VideoPlayer.route ||
        currentRoute == Screen.AudioPlayer.route ||
        currentRoute == Screen.KidsMode.route ||
        currentRoute == Screen.PrivateVault.route ||
        currentRoute == Screen.Settings.route ||
        currentRoute == Screen.UltraShare.route
    val hasActivePlayback = playerController != null &&
        activeMedia3Item != null &&
        playerController?.playbackState != Player.STATE_IDLE &&
        !resolvedMediaId.isNullOrBlank()

    Scaffold(
        bottomBar = {
            Column {
                MiniPlayerDock(
                    visible = !hideMiniPlayer && hasActivePlayback,
                    media = miniDomainMedia,
                    media3Item = activeMedia3Item,
                    isPlaying = miniIsPlaying,
                    positionMs = miniPositionMs,
                    durationMs = miniDurationMs,
                    hasPrevious = playerController?.hasPreviousMediaItem() == true || miniCurrentIndex > 0,
                    hasNext = playerController?.hasNextMediaItem() == true || (miniQueueSize > 0 && miniCurrentIndex < miniQueueSize - 1),
                    addNavigationBarPadding = !showBottomBar,
                    onOpenPlayer = {
                        val id = resolvedMediaId ?: return@MiniPlayerDock
                        val domain = miniDomainMedia
                        if (domain != null) {
                            navController.openMedia(domain)
                        } else {
                            val mime = activeMedia3Item?.localConfiguration?.mimeType.orEmpty()
                            if (mime.startsWith("video/", ignoreCase = true)) {
                                navController.navigate(Screen.VideoPlayer.create(id))
                            } else {
                                navController.openNetworkMedia(id)
                            }
                        }
                    },
                    onTogglePlayPause = playerViewModel::togglePlayPause,
                    onPrevious = playerViewModel::seekToPrevious,
                    onNext = playerViewModel::seekToNext,
                    onDismiss = playerViewModel::dismissMiniPlayer
                )
                if (showBottomBar) {
                    MalekPlayBottomBar(
                        navController = navController,
                        currentRoute = currentRoute
                    )
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = if (parentalControl.isEnabled) Screen.KidsMode.route
                else externalUri?.let { Screen.VideoPlayer.create(it.toString()) } ?: Screen.Home.route,
            modifier = Modifier.fillMaxSize(),
            enterTransition = {
                fadeIn(tween(ANIM_MS)) + scaleIn(
                    initialScale = 0.985f,
                    animationSpec = tween(ANIM_MS)
                )
            },
            exitTransition = {
                fadeOut(tween(ANIM_MS)) + scaleOut(
                    targetScale = 0.985f,
                    animationSpec = tween(ANIM_MS)
                )
            }
        ) {
            composable(Screen.KidsMode.route) {
                val enteredAsKidsMode = parentalControl.isEnabled
                KidsModeScreen(
                    onBack = {
                        if (enteredAsKidsMode) {
                            navController.navigate(Screen.Home.route) {
                                popUpTo(Screen.KidsMode.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        } else {
                            navController.popBackStack()
                        }
                    },
                    onPlay = { item -> openMedia(item) }
                )
            }

            composable(Screen.Home.route) {
                HomeScreen(
                    onOpenMedia = { openMedia(it) },
                    onOpenSettings = { navController.navigate(Screen.Settings.route) },
                    onOpenLibrary = { navController.navigate(Screen.Local.route) },
                    onOpenMovies = { navController.navigate(Screen.Movies.route) },
                    onOpenSeries = { navController.navigate(Screen.Series.route) },
                    onOpenMusic = { navController.navigate(Screen.Music.route) },
                    onOpenFavourites = { navController.navigate(Screen.Favourites.route) },
                    onOpenPlaylists = { navController.navigate(Screen.Playlists.route) },
                    onOpenNetwork = { navController.navigate(Screen.Network.route) },
                    onOpenUltraShare = {
                        pendingGroupScreenMirrorEntry = false
                        navController.navigate(Screen.UltraShare.route)
                    },
                    onOpenGroupScreenMirror = {
                        pendingGroupScreenMirrorEntry = true
                        navController.navigate(Screen.UltraShare.route)
                    },
                    contentPadding = padding
                )
            }

            composable(Screen.Movies.route) {
                VideoCategoryScreen(series = false, onBack = { navController.popBackStack() }, onOpenMedia = { openMedia(it) }, onSendMedia = { media -> openTransferForUris(media.map { it.uri }) })
            }

            composable(Screen.Series.route) {
                VideoCategoryScreen(series = true, onBack = { navController.popBackStack() }, onOpenMedia = { openMedia(it) }, onSendMedia = { media -> openTransferForUris(media.map { it.uri }) })
            }

            composable(Screen.Local.route) {
                LocalScreen(
                    onOpenMedia = { item -> openMedia(item) },
                    onOpenFolder = { path -> navController.navigate(Screen.Folder.create(path)) },
                    onSendMedia = { media -> openTransferForUris(media.map { it.uri }) },
                    onOpenSettings = { navController.navigate(Screen.Settings.route) },
                    onOpenVault = { navController.navigate(Screen.PrivateVault.route) },
                    contentPadding = padding
                )
            }

            composable(Screen.PrivateVault.route) {
                PrivateVaultScreen(onBack = { navController.popBackStack() })
            }

            composable(Screen.Music.route) {
                MusicScreen(
                    onOpenMedia = { item -> openMedia(item) },
                    contentPadding = padding,
                    onSendMedia = { media -> openTransferForUris(media.map { it.uri }) }
                )
            }

            composable(Screen.Network.route) {
                NetworkScreen(
                    onOpenMedia = navController::openNetworkMedia,
                    contentPadding = padding,
                    onOpenUltraShare = { navController.navigate(Screen.UltraShare.route) }
                )
            }

            // =========================================================
            // 🔥 قسم النقل الجديد (Transfer / UltraShare) 🔥
            // =========================================================
            
            // UltraShare multi-screen experience: each sharing workflow is presented as its own focused page.
            composable(Screen.UltraShare.route) {
                UltraShareExperienceScreen(
                    contentPadding = padding,
                    initialUris = pendingTransferUris,
                    onInitialUrisConsumed = { pendingTransferUris = emptyList() },
                    initialOpenScreenMirror = pendingGroupScreenMirrorEntry,
                    onScreenMirrorEntryConsumed = { pendingGroupScreenMirrorEntry = false },
                    onBack = {
                        pendingTransferUris = emptyList()
                        pendingGroupScreenMirrorEntry = false
                        navController.popBackStack()
                    }
                )
            }



            composable(Screen.Profile.route) {
                ProfileScreen(
                    onOpenMedia = { item -> openMedia(item) },
                    onOpenSettings = { navController.navigate(Screen.Settings.route) },
                    contentPadding = padding
                )
            }

            // ... (باقي الشاشات كما هي) ...
            composable(
                route = Screen.VideoPlayer.route,
                arguments = listOf(navArgument(Screen.VideoPlayer.ARG_MEDIA_ID) {
                    type = androidx.navigation.NavType.StringType
                }),
                enterTransition = {
                    slideInVertically(tween(ANIM_MS)) { it } + fadeIn(tween(ANIM_MS))
                },
                exitTransition = {
                    slideOutVertically(tween(ANIM_MS)) { it } + fadeOut(tween(ANIM_MS))
                }
            ) { entry ->
                val mediaId = entry.arguments?.getString(Screen.VideoPlayer.ARG_MEDIA_ID)
                    ?.let { Uri.decode(it) }.orEmpty()
                if (!parentalControl.isEnabled || parentalControl.isMediaAllowed(mediaId)) {
                    VideoPlayerScreen(
                        mediaId = mediaId,
                        onBack = { navController.popBackStack() }
                    )
                } else {
                    KidsModeScreen(
                        onBack = {
                            navController.navigate(Screen.Home.route) {
                                popUpTo(Screen.KidsMode.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        },
                        onPlay = { item -> openMedia(item) }
                    )
                }
            }

            composable(
                route = Screen.AudioPlayer.route,
                arguments = listOf(navArgument(Screen.AudioPlayer.ARG_MEDIA_ID) {
                    type = androidx.navigation.NavType.StringType
                }),
                enterTransition = {
                    slideInVertically(tween(ANIM_MS)) { it } + fadeIn(tween(ANIM_MS))
                },
                exitTransition = {
                    slideOutVertically(tween(ANIM_MS)) { it } + fadeOut(tween(ANIM_MS))
                }
            ) { entry ->
                val mediaId = entry.arguments?.getString(Screen.AudioPlayer.ARG_MEDIA_ID)
                    ?.let { Uri.decode(it) }.orEmpty()
                if (!parentalControl.isEnabled || parentalControl.isMediaAllowed(mediaId)) {
                    AudioPlayerScreen(
                        mediaId = mediaId,
                        onBack = { navController.popBackStack() }
                    )
                } else {
                    KidsModeScreen(
                        onBack = {
                            navController.navigate(Screen.Home.route) {
                                popUpTo(Screen.KidsMode.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        },
                        onPlay = { item -> openMedia(item) }
                    )
                }
            }

            composable(
                route = Screen.Folder.route,
                arguments = listOf(navArgument(Screen.Folder.ARG_PATH) {
                    type = androidx.navigation.NavType.StringType
                })
            ) { entry ->
                val path = entry.arguments?.getString(Screen.Folder.ARG_PATH)
                    ?.let { Uri.decode(it) }.orEmpty()
                LocalFolderScreen(
                    folderPath = path,
                    onBack = { navController.popBackStack() },
                    onOpenMedia = { item -> openMedia(item) },
                    contentPadding = padding,
                    onSendMedia = { selectedMedia: List<MediaItem> ->
                        openTransferForUris(selectedMedia.map { selectedItem: MediaItem -> selectedItem.uri })
                    }
                )
            }

            composable(
                route = Screen.Playlist.route,
                arguments = listOf(navArgument(Screen.Playlist.ARG_PLAYLIST_ID) {
                    type = androidx.navigation.NavType.StringType
                })
            ) { entry ->
                val id = entry.arguments?.getString(Screen.Playlist.ARG_PLAYLIST_ID)
                    ?.let { Uri.decode(it) }.orEmpty()
                PlaylistScreen(
                    playlistId = id,
                    onBack = { navController.popBackStack() },
                    onOpenMedia = { item -> openMedia(item) },
                    contentPadding = padding
                )
            }

            composable(Screen.Favourites.route) {
                FavouritesScreen(
                    onBack = { navController.popBackStack() },
                    onOpenMedia = { item -> openMedia(item) }
                )
            }

            composable(Screen.Playlists.route) {
                PlaylistLibraryScreen(
                    onOpenPlaylist = { id -> navController.navigate(Screen.Playlist.create(id)) }
                )
            }

            composable(
                route = Screen.Settings.route,
                enterTransition = { slideIntoSlideUp() },
                exitTransition = { slideOutOfSlideDown() }
            ) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenKidsContent = { navController.navigate(Screen.KidsMode.route) },
                    onKidsModeEnabled = {
                        navController.navigate(Screen.KidsMode.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onOpenVault = { navController.navigate(Screen.PrivateVault.route) }
                )
            }
        }
    }
}

/**
 * Switch primary tabs from one stable root.
 */
private fun NavHostController.navigateToTopLevel(destination: TopLevelDestination) {
    val route = destination.screen.route
    if (currentDestination?.route == route) return

    navigate(route) {
        popUpTo(Screen.Home.route) {
            inclusive = false
            saveState = false
        }
        launchSingleTop = true
        restoreState = false
    }
}

/** Routes network media by its remote file extension */
private fun NavHostController.openNetworkMedia(rawUri: String) {
    val extension = Uri.parse(rawUri).lastPathSegment
        ?.substringAfterLast('.', "")
        ?.lowercase()
        .orEmpty()
    val audioExtensions = setOf(
        "mp3", "m4a", "m4b", "aac", "flac", "wav", "ogg", "oga", "opus",
        "wma", "aiff", "aif", "alac", "amr", "mid", "midi", "3ga"
    )
    navigate(
        if (extension in audioExtensions) Screen.AudioPlayer.create(rawUri)
        else Screen.VideoPlayer.create(rawUri)
    )
}

/** Routes audio to the audio player and video to the video player. */
private fun NavHostController.openMedia(item: MediaItem) {
    val route = if (item.isVideo) {
        Screen.VideoPlayer.create(item.id)
    } else {
        Screen.AudioPlayer.create(item.id)
    }
    navigate(route)
}

private fun AnimatedContentTransitionScope<*>.slideIntoSlideUp() =
    slideInVertically(tween(ANIM_MS)) { it } + fadeIn(tween(ANIM_MS))

private fun AnimatedContentTransitionScope<*>.slideOutOfSlideDown() =
    slideOutVertically(tween(ANIM_MS)) { it } + fadeOut(tween(ANIM_MS))

@Composable
private fun MalekPlayBottomBar(
    navController: NavHostController,
    currentRoute: String?
) {
    val barShape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    val barBorder = Brush.horizontalGradient(
        listOf(
            Color.Transparent,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.42f),
            Color.White.copy(alpha = 0.10f),
            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.24f),
            Color.Transparent
        )
    )
    NavigationBar(
        modifier = Modifier
            .fillMaxWidth()
            .clip(barShape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.98f),
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.99f),
                        MaterialTheme.colorScheme.background
                    )
                ),
                barShape
            )
            .border(BorderStroke(1.dp, barBorder), barShape),
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
    ) {
        BOTTOM_DESTINATIONS.forEach { destination ->
            val selected = currentRoute == destination.screen.route
            val label = stringResourceByName(destination.labelRes)
            val iconScale by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (selected) 1.08f else 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                ),
                label = "bottom-nav-icon-scale"
            )
            NavigationBarItem(
                modifier = Modifier.testTag("bottom_nav_${destination.name.lowercase()}"),
                selected = selected,
                onClick = {
                    navController.navigateToTopLevel(destination)
                },
                icon = {
                    Icon(
                        imageVector = destination.icon(),
                        contentDescription = label,
                        modifier = Modifier
                            .size(23.dp)
                            .graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            }
                    )
                },
                label = {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
                )
            )
        }
    }
}

@Composable
private fun TopLevelDestination.icon() = when (this) {
    TopLevelDestination.HOME -> Icons.Filled.Home
    TopLevelDestination.MOVIES -> Icons.Filled.Movie
    TopLevelDestination.SERIES -> Icons.Filled.Tv
    TopLevelDestination.MUSIC -> Icons.Filled.LibraryMusic
    TopLevelDestination.LOCAL -> Icons.Filled.Folder
    TopLevelDestination.FAVOURITES -> Icons.Filled.Favorite
    TopLevelDestination.PLAYLISTS -> Icons.Filled.QueueMusic
    TopLevelDestination.ULTRA_SHARE -> Icons.Filled.SwapHoriz
}
