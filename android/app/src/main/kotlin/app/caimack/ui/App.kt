// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.heightIn
import app.caimack.api.withNetworkRetries
import app.caimack.haptics.PlayerHaptic
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.navigation.NavController
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.caimack.BuildConfig
import app.caimack.R
import app.caimack.api.Track
import app.caimack.api.PlaybackCollection
import app.caimack.api.User
import app.caimack.audiobooks.Audiobook
import app.caimack.audiobooks.AudiobookPlaybackState
import app.caimack.playback.PlayerState
import kotlin.reflect.KClass
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable data object HomeRoute
@Serializable
data class SearchRoute(val category: String = "") {
    constructor(category: SearchCategory) : this(category.name)

    fun initialCategory(): SearchCategory? = SearchCategory.entries.firstOrNull { it.name == category }
}
@Serializable data class FavoritesRoute(val downloadedOnly: Boolean = false)
@Serializable data class RecentRoute(val downloadedOnly: Boolean = false)
@Serializable data object SettingsRoute
@Serializable data class ListeningRoute(val week: String = "", val view: String = "overview")
@Serializable data object DownloadsRoute
@Serializable data object LibraryRoute
@Serializable data object SavedAudiobooksRoute
@Serializable data class AudiobookRoute(val id: String)
@Serializable data class SettingsSectionRoute(val section: String)
@Serializable data class AlbumRoute(val id: String, val downloadedOnly: Boolean = false)
@Serializable data class ArtistRoute(val id: String, val downloadedOnly: Boolean = false)
@Serializable data class PlaylistRoute(val id: String, val downloadedOnly: Boolean = false)
@Serializable data class GenreRoute(val id: String, val name: String)
@Serializable data class MixRoute(val kind: String)

private data class Tab(val route: Any, val type: KClass<*>, val label: Int, val icon: ImageVector)

private val tabs = listOf(
    Tab(HomeRoute, HomeRoute::class, R.string.nav_home, Lucide.House),
    Tab(SearchRoute(), SearchRoute::class, R.string.nav_search, Lucide.Search),
    Tab(LibraryRoute, LibraryRoute::class, R.string.nav_library, Lucide.LibraryBig),
)

private const val SAVED_TAB = "tab-index"
private const val RESELECT = "tab-reselection"

private fun NavDestination.primaryTabIndex(): Int? = tabs.indexOfFirst { hasRoute(it.type) }.takeIf { it >= 0 }

private fun NavController.backStackTabIndex(): Int? =
    tabs.indexOfLast { tab -> runCatching { getBackStackEntry(tab.type) }.isSuccess }.takeIf { it >= 0 }

internal fun NavBackStackEntry.tabIndex(): Int? = destination.primaryTabIndex() ?: savedStateHandle[SAVED_TAB]

internal fun NavController.selectedTab(): Int? = currentBackStackEntry?.tabIndex() ?: backStackTabIndex()

internal fun adjacentTab(index: Int, step: Int): Any? = tabs.getOrNull(index + step)?.route

private fun NavController.recordDetailTab() {
    val entry = currentBackStackEntry ?: return
    if (entry.tabIndex() == null) entry.savedStateHandle[SAVED_TAB] = backStackTabIndex()
}

@Composable
internal fun NavBackStackEntry.reselection(): Int =
    savedStateHandle.getStateFlow(RESELECT, 0).collectAsStateWithLifecycle().value

internal fun NavController.openSection(route: Any) {
    // Both ends of the transition can be details. Resolve each while its tab root is on the stack.
    recordDetailTab()
    // Settings belongs to the account, not to a tab's saved navigation history.
    var closingSettings = false
    while (currentDestination?.let { it.hasRoute(SettingsRoute::class) || it.hasRoute(SettingsSectionRoute::class) || it.hasRoute(ListeningRoute::class) } == true) {
        closingSettings = true
        if (!popBackStack()) break
    }
    val root = when {
        currentDestination?.hasRoute(route::class) == true -> currentBackStackEntry
        currentDestination?.primaryTabIndex() == null -> runCatching { getBackStackEntry(route::class) }.getOrNull()
        else -> null
    }
    if (root != null) {
        val atRoot = root == currentBackStackEntry
        if (!atRoot) popBackStack(route::class, inclusive = false)
        // Closing a search result returns to its query. Only an explicit reselection resets a tab.
        if (!closingSettings && (atRoot || route !is SearchRoute)) {
            root.savedStateHandle[RESELECT] = (root.savedStateHandle.get<Int>(RESELECT) ?: 0) + 1
        }
        return
    }

    // A Home shortcut requests a particular search category, even if an old search is saved.
    if (route is SearchRoute && route.category.isNotEmpty()) clearBackStack(SearchRoute::class)
    navigate(route) {
        // Save the whole tab, including Home, so each tab owns its detail stack.
        popUpTo(graph.id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
    recordDetailTab()
}

@Composable
fun App(user: User, dark: Boolean, colorway: Colorway, applySystemBars: (Boolean, Boolean) -> Unit) {
    val container = LocalContainer.current
    val playbackState = container.player.state.collectAsStateWithLifecycle()
    val playback by playbackState
    val sync by container.syncStore.enabledState.collectAsStateWithLifecycle()
    val librarySync by remember(container) { derivedStateOf { sync && container.syncStore.active } }
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val audiobookPlayback = if (audiobooksEnabled) container.audiobookPlayback.state.collectAsStateWithLifecycle() else null
    val bookId by remember(audiobookPlayback) { derivedStateOf { audiobookPlayback?.value?.bookId } }
    val activeAudiobook = if (bookId == null) null else {
        val catalog by container.audiobookStore.state.collectAsStateWithLifecycle()
        remember(bookId, catalog.books) { catalog.books.firstOrNull { it.id == bookId } }
    }
    val bookCover = audiobookCover(activeAudiobook)
    val toneEnabled by container.appearance.coverTone.collectAsStateWithLifecycle()
    val newYearMode by container.appearance.newYearMode.collectAsStateWithLifecycle()
    val newYear = rememberNewYearActive(newYearMode)
    val artworkRevision by container.artworkIndexRevision.collectAsStateWithLifecycle()
    val syncArtworkRevision by container.syncStore.artworkRevision.collectAsStateWithLifecycle()
    val resolveArtwork = remember(container, user.id) { container::cachedArtwork }
    val systemMotion = systemMotionEnabled()
    val playerEffects by container.appearance.playerEffects.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalSystemMotion provides systemMotion,
        LocalPlayerMotion provides (systemMotion && playerEffects),
        LocalRowPlayback provides playbackState,
        LocalLibrarySync provides librarySync,
        LocalArtworkRevision provides (artworkRevision + syncArtworkRevision),
        LocalArtworkResolver provides resolveArtwork,
        LocalUiHaptics provides rememberPlayerHaptics(),
        LocalNewYearActive provides newYear,
    ) {
        val adaptive = colorway == Colorway.Cover
        val cover = if (activeAudiobook != null) bookCover else playback.current?.let { trackCover(it) }
        val loadedTone = rememberLoadedPlayerTone(cover)
        val tone = rememberSettledPlayerTone(cover, loadedTone)
        val palette = if (adaptive) {
            rememberCoverPalette(dark, tone)
        } else {
            paletteOf(colorway, dark)
        }
        CaimackTheme(dark = dark, colorway = colorway, palette = palette) {
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    AppContent(user, playback, activeAudiobook, audiobookPlayback, bookCover, toneEnabled, tone, applySystemBars)
                    if (newYear) {
                        NewYearSnow(if (dark) Color(0xFFE9F9EE) else Color(0xFF5E8A7B), Modifier.matchParentSize())
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun AppContent(
    user: User,
    playback: PlayerState,
    activeAudiobook: Audiobook?,
    audiobookPlayback: State<AudiobookPlaybackState?>?,
    bookCover: String?,
    toneEnabled: Boolean,
    coverTone: PlayerBackdropTone?,
    applySystemBars: (Boolean, Boolean) -> Unit,
) {
    val palette = LocalPalette.current
    val newYear = LocalNewYearActive.current
    val container = LocalContainer.current
    val nav = rememberNavController()
    val entry = nav.currentBackStackEntryAsState().value
    val destination = entry?.destination
    val collectionPage = destination?.let { it.hasRoute<AlbumRoute>() || it.hasRoute<PlaylistRoute>() } == true
    val primaryPage = destination == null || tabs.any { destination.hasRoute(it.type) }
    val searchPage = destination?.hasRoute<SearchRoute>() == true
    LaunchedEffect(destination) {
        if (container.audiobooksEnabled.value && destination != null && (
                destination.hasRoute<HomeRoute>() || searchPage ||
                destination.hasRoute<LibraryRoute>() || destination.hasRoute<SavedAudiobooksRoute>() ||
                destination.hasRoute<AudiobookRoute>()
            )
        ) container.audiobookStore.requestRefreshIfStale()
    }
    BackHandler((searchPage || destination?.hasRoute<LibraryRoute>() == true) && nav.previousBackStackEntry == null) {
        nav.openSection(HomeRoute)
    }
    val scope = rememberCoroutineScope()
    val serverAddress by container.server.url.collectAsStateWithLifecycle()
    val offlineLibrary by container.libraryCache.offline.collectAsStateWithLifecycle()
    val serverVersion by container.serverConfig.version.collectAsStateWithLifecycle()
    val version = serverVersion?.takeIf { it.address == serverAddress }
    val versionLabel = version?.version.orEmpty()
    var dismissedVersion by rememberSaveable { mutableStateOf<String?>(null) }
    val warnVersion = !offlineLibrary && version != null &&
        versionLabel != BuildConfig.VERSION_NAME && versionLabel != dismissedVersion
    LifecycleStartEffect(serverAddress, offlineLibrary) {
        val refresh = scope.launch {
            while (isActive) {
                runCatching { container.serverConfig.refresh() }
                delay(120_000)
            }
        }
        onStopOrDispose { refresh.cancel() }
    }
    val snackbar = remember { SnackbarHostState() }
    var account by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val openAccount = hapticClick(PlayerHaptic.Button) {
        focus.clearFocus()
        account = true
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val openAudiobook = audiobooksEnabled && container.audiobookPlayback.openFromNotification.collectAsStateWithLifecycle().value
    val catalog by container.localLibrary.collectAsStateWithLifecycle()
    val localLibrary = catalog.takeIf { it.account == container.accountKey } ?: app.caimack.playback.LocalLibrary()
    val availableTracks = localLibrary.trackIds
    val tabResults = remember(container.accountKey, offlineLibrary, localLibrary) {
        if (offlineLibrary) android.util.LruCache<String, Any>(5) else null
    }
    val appUpdate by container.updates.state.collectAsStateWithLifecycle()
    var updateDetails by rememberSaveable { mutableStateOf(false) }
    fun playTracks(tracks: List<Track>, index: Int, downloadedOnly: Boolean) {
        val selected = tracks.getOrNull(index)?.id ?: return
        val playable = if (downloadedOnly) tracks.filter { container.locallyAvailable(it.id) } else container.playable(tracks)
        val start = playable.indexOfFirst { it.id == selected }
        if (downloadedOnly && start < 0) return
        if (playable.isNotEmpty()) {
            val entry = nav.currentBackStackEntry
            val source = sourceOf(entry)
            val collection = when (source) {
                "album" -> entry?.toRoute<AlbumRoute>()?.let { PlaybackCollection("album", it.id) }
                "playlist" -> entry?.toRoute<PlaylistRoute>()?.let { PlaybackCollection("playlist", it.id) }
                else -> null
            }
            container.player.play(playable, start.coerceAtLeast(0), source, collection,
                downloadedOnly = downloadedOnly,
                offline = source?.startsWith("mix:") == true && (container.syncStore.active || container.libraryCache.offline.value))
        }
    }
    val play: (List<Track>, Int) -> Unit = { tracks, index -> playTracks(tracks, index, false) }
    val playDownloads: (List<Track>, Int) -> Unit = { tracks, index -> playTracks(tracks, index, true) }

    val hasPlayback = activeAudiobook != null || playback.current != null
    val full = expanded && hasPlayback
    val playerVisibility = remember { MutableTransitionState(false) }
    playerVisibility.targetState = full
    val swipes = remember(scope) { SectionSwipes(scope) }
    val swipeModifier = if (account || full || !playerVisibility.isIdle || entry == null) Modifier
        else Modifier.sectionSwipes(swipes, nav, entry) { account = true }
    // The player enters from the navigation bar and covers the status bar last.
    val darkStatus = palette.dark || (playerVisibility.currentState && full)
    val darkNavigation = palette.dark || playerVisibility.currentState || full
    LaunchedEffect(darkStatus, darkNavigation) { applySystemBars(darkStatus, darkNavigation) }
    val libraryDensity by container.appearance.libraryDensity.collectAsStateWithLifecycle()

    val colorway = LocalColorway.current
    val tone = coverTone?.takeIf { toneEnabled }?.let { CoverTone(it.hue, it.chroma) }
    val toneTarget = if (colorway == Colorway.Graphite && palette.dark) Color.Transparent else tone?.color(palette, colorway) ?: Color.Transparent
    val motion = playerMotionEnabled()
    val nowPlayingTone = animateColorAsState(toneTarget, tween(if (motion) 900 else 0), label = "tone")

    LaunchedEffect(Unit) { container.player.connect() }

    LaunchedEffect(hasPlayback) {
        if (!hasPlayback) expanded = false
    }

    LaunchedEffect(user.id) {
        runCatching { container.accountSettings.sync { withNetworkRetries { container.api.settings() } } }
    }

    val navigate: (Any) -> Unit = { route ->
        focus.clearFocus()
        account = false
        expanded = false
        nav.navigate(route) { launchSingleTop = true }
    }

    LaunchedEffect(openAudiobook, activeAudiobook?.id) {
        if (openAudiobook && activeAudiobook != null) {
            container.audiobookPlayback.openFromNotification.value = false
            focus.clearFocus()
            account = false
            expanded = true
        }
    }

    SharedTransitionLayout {
    CompositionLocalProvider(
        LocalNowPlayingTransition provides remember(this, full) { NowPlayingTransition(this, full) },
        LocalLibraryDensity provides libraryDensity,
        LocalNavigate provides navigate,
        LocalOfflineLibrary provides offlineLibrary,
        LocalTabResults provides tabResults,
        LocalAvailableTracks provides availableTracks,
        LocalAvailableCollections provides localLibrary.collections,
        LocalNowPlayingTone provides nowPlayingTone,
        LocalNowPlayingCoverTone provides coverTone,
        LocalToneEnabled provides toneEnabled,
        LocalSnackbar provides snackbar,
        LocalNewYearOverlayInset provides if (newYear && !warnVersion && !appUpdate.showBanner) NewYearGarlandInset else 0.dp,
    ) {
    YearHost { navigate(PlaylistRoute(it)) }
    SettingsDrawer(
        open = account,
        swipes = swipes,
        onClose = { account = false },
        menu = {
            SettingsMenu(user, onClose = { focus.clearFocus(); account = false }, onSignOut = {
                account = false
                container.activeBookPlayer?.pauseForMusic()
                container.player.stop()
                scope.launch { container.session.logout() }
            })
        },
    ) {
    Box(Modifier.fillMaxSize()) {
    PlayerScaffold(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            // Keep the navigation stack and shared cover in place, but skip
            // drawing the entire feed once the opaque player has settled.
            .drawWithContent { if (!full || !playerVisibility.isIdle) drawContent() }
            .then(if (full) Modifier.clearAndSetSemantics {} else Modifier),
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                Snackbar(
                    snackbarData = data,
                    shape = Radius.panel,
                    containerColor = palette.popover,
                    contentColor = palette.foreground,
                    actionColor = palette.primary,
                    dismissActionContentColor = palette.muted,
                )
            }
        },
        topBar = {
            Column(if (!collectionPage || warnVersion || appUpdate.showBanner) Modifier.statusBarsPadding() else Modifier) {
                if (newYear && (!collectionPage || warnVersion || appUpdate.showBanner)) {
                    androidx.compose.foundation.layout.Spacer(Modifier.height(NewYearGarlandInset))
                }
                if (!collectionPage && !primaryPage) NavigationToolbar(nav, user, onBack = { nav.popBackStack() }, onAccount = openAccount)
                if (warnVersion || appUpdate.showBanner) {
                    Column {
                        if (warnVersion) ServerVersionBanner(versionLabel, onDismiss = { dismissedVersion = versionLabel })
                        if (appUpdate.showBanner) {
                            UpdateBanner(appUpdate, onDetails = { updateDetails = true }, onDismiss = { container.updates.dismiss() })
                        }
                    }
                }
            }
        },
        bottomBar = {
            BottomBar(nav, swipeModifier)
        },
        miniPlayer = {
            val bookPlayback = audiobookPlayback?.value?.takeIf { it.bookId == activeAudiobook?.id }
            if (activeAudiobook != null && bookPlayback != null) {
                AudiobookMiniPlayer(activeAudiobook, bookPlayback, bookCover,
                    onOpen = { expanded = true })
            } else MiniPlayer(playback) { expanded = true }
        },
    ) { padding ->
        val home = remember { TabPage() }
        val search = remember { TabPage() }
        val library = remember { TabPage() }
        Box(
            modifier = Modifier.padding(padding)
                .consumeWindowInsets(PaddingValues(
                    top = if (collectionPage) padding.calculateTopPadding() else 0.dp,
                    bottom = if (searchPage) padding.calculateBottomPadding() else 0.dp,
                ))
                .fillMaxSize().background(palette.background)
                .then(if (primaryPage) swipeModifier else Modifier)
                .clipToBounds().graphicsLayer { translationX = swipes.pageOffset },
        ) {
            home.Content { reset, _ ->
                key(reset) {
                    var category by rememberSaveable { mutableStateOf("all") }
                    var downloads by rememberSaveable { mutableStateOf(false) }
                    HomeScreen(nav, category, downloads, account = { AccountButton(user, openAccount) }) { selected, downloaded ->
                        category = selected
                        downloads = downloaded
                    }
                }
            }
            search.Content { reset, category ->
                SearchScreen(nav, play, category, reset) {
                    AccountButton(user, openAccount)
                }
            }
            library.Content { reset, _ ->
                key(reset) { LibraryScreen(nav, account = { AccountButton(user, openAccount) }) }
            }
            AppNavHost(nav, Modifier.fillMaxSize()) {
                composable<HomeRoute> { home.Destination(it) }
                composable<SearchRoute> { search.Destination(it, it.toRoute<SearchRoute>().initialCategory()) }
                composable<LibraryRoute> { library.Destination(it) }
                composable<SavedAudiobooksRoute> { LibraryScreen(nav, initialFilter = if (audiobooksEnabled) "audiobook" else "all") }
                composable<AudiobookRoute> {
                    if (audiobooksEnabled) AudiobookDetail(it.toRoute<AudiobookRoute>().id)
                    else LaunchedEffect(nav) { nav.popBackStack() }
                }
                composable<FavoritesRoute> {
                    if (it.toRoute<FavoritesRoute>().downloadedOnly) DownloadedTrackPage(playDownloads, favorites = true)
                    else FavoritesScreen(play)
                }
                composable<RecentRoute> {
                    if (it.toRoute<RecentRoute>().downloadedOnly) DownloadedTrackPage(playDownloads, favorites = false)
                    else RecentScreen(play)
                }
                composable<ListeningRoute> { entry ->
                    val route = entry.toRoute<ListeningRoute>()
                    ListeningScreen(route.week, route.view) { week, view -> nav.navigate(ListeningRoute(week, view)) }
                }
                composable<DownloadsRoute> { DownloadsScreen(playDownloads) }
                composable<SettingsSectionRoute> { SettingsScreen(SettingsCategory.of(it.toRoute<SettingsSectionRoute>().section)) }
                composable<AlbumRoute> {
                    val album = it.toRoute<AlbumRoute>()
                    AlbumScreen(album.id, nav, if (album.downloadedOnly) playDownloads else play, album.downloadedOnly) { AccountButton(user, openAccount) }
                }
                composable<ArtistRoute> {
                    val artist = it.toRoute<ArtistRoute>()
                    ArtistScreen(artist.id, nav, if (artist.downloadedOnly) playDownloads else play, artist.downloadedOnly)
                }
                composable<PlaylistRoute> {
                    val playlist = it.toRoute<PlaylistRoute>()
                    PlaylistScreen(playlist.id, if (playlist.downloadedOnly) playDownloads else play,
                        onBack = { nav.popBackStack() }, downloadedOnly = playlist.downloadedOnly) { AccountButton(user, openAccount) }
                }
                composable<GenreRoute> { it.toRoute<GenreRoute>().let { route -> GenreScreen(route.id, route.name, play) } }
                composable<MixRoute> { MixScreen(it.toRoute<MixRoute>().kind, play) }
            }
        }
    }
    if (newYear) {
        Box(Modifier.align(Alignment.TopCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .statusBarsPadding()) { NewYearGarland() }
    }
    }

    AnimatedVisibility(
        visibleState = playerVisibility,
        enter = slideInVertically(tween(if (motion) NOW_PLAYING_TRANSITION_MS else 0, easing = FastOutSlowInEasing)) { it },
        exit = slideOutVertically(tween(if (motion) NOW_PLAYING_TRANSITION_MS else 0, easing = FastOutSlowInEasing)) { it },
    ) {
        CompositionLocalProvider(LocalFullPlayerVisibility provides this) {
            val bookPlayback = audiobookPlayback?.value?.takeIf { it.bookId == activeAudiobook?.id }
            if (activeAudiobook != null && bookPlayback != null) {
                AudiobookFullPlayer(activeAudiobook, bookPlayback, bookCover,
                    onOpenBook = { navigate(AudiobookRoute(activeAudiobook.id)) }, onClose = { expanded = false })
            } else FullPlayer(playback) { expanded = false }
        }
    }
    }
    }
    }

    if (updateDetails) appUpdate.release?.let { UpdateDetails(it) { updateDetails = false } }

}

@Composable
internal fun SheetRow(label: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val tint = if (enabled) palette.muted else palette.faint
    Row(
        Modifier.fillMaxWidth().clip(Radius.row).clickable(enabled = enabled, role = Role.Button,
            onClick = hapticClick(PlayerHaptic.Button, onClick)).heightIn(min = 48.dp).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, Modifier.weight(1f), style = Type.small.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) palette.foreground else tint)
    }
}

@Composable
private fun NavigationToolbar(nav: NavController, user: User, onBack: () -> Unit, onAccount: () -> Unit) {
    val palette = LocalPalette.current
    val entry = nav.currentBackStackEntryAsState().value
    val destination = entry?.destination
    val listening = entry?.takeIf { destination?.hasRoute(ListeningRoute::class) == true }?.toRoute<ListeningRoute>()
    val settingsCategory = entry?.takeIf { destination?.hasRoute(SettingsSectionRoute::class) == true }
        ?.toRoute<SettingsSectionRoute>()?.section?.let(SettingsCategory::of)
    val isSettings = destination?.let { it.hasRoute(SettingsRoute::class) || it.hasRoute(SettingsSectionRoute::class) || it.hasRoute(ListeningRoute::class) } == true
    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(Lucide.ArrowLeft, stringResource(R.string.nav_back), tint = palette.foreground)
        }
        if (isSettings) {
            Text(
                stringResource(when (listening?.view) {
                    "minutes" -> R.string.listening_minutes
                    "artists" -> R.string.listening_artists
                    "songs" -> R.string.listening_songs
                    "decade", "artistShare", "variety" -> R.string.listening_insights
                    "overview" -> R.string.listening_header
                    else -> settingsCategory?.title ?: R.string.settings_title
                }),
                style = if (listening != null) Type.body.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold) else Type.title.copy(fontSize = 18.sp, letterSpacing = (-0.025).em),
                textAlign = if (listening != null) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        }
        if (listening != null) {
            androidx.compose.foundation.layout.Spacer(Modifier.width(48.dp))
        } else AccountButton(user, onAccount)
    }
}

@Composable
internal fun TabHeader(
    account: @Composable () -> Unit,
    leadingIcon: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = if (leadingIcon) 4.dp else 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
        account()
    }
}

@Composable
internal fun DownloadsButton(nav: NavController) {
    IconButton(onClick = { nav.navigate(DownloadsRoute) }) {
        Icon(Lucide.CircleArrowDown, stringResource(R.string.downloads_title), tint = LocalPalette.current.muted)
    }
}

@Composable
private fun AccountButton(user: User, onAccount: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = stringResource(R.string.nav_account), onClick = onAccount),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(palette.selection), contentAlignment = Alignment.Center) {
            Text(user.username.take(1).uppercase(), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = palette.primary)
        }
    }
}

@Composable
internal fun BottomBar(nav: NavController, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val focus = LocalFocusManager.current
    val entry by nav.currentBackStackEntryAsState()
    val section = remember(entry) { nav.selectedTab() }
    Column(Modifier.background(palette.card).navigationBarsPadding()) {
        HorizontalDivider(color = palette.border)
        Row(modifier.fillMaxWidth().heightIn(min = 64.dp).selectableGroup()) {
            tabs.forEachIndexed { index, tab ->
                val active = section == index
                TabItem(stringResource(tab.label), tab.icon, active) {
                    focus.clearFocus()
                    nav.openSection(tab.route)
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TabItem(label: String, icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val feedback = remember { InsetRipple() }
    Column(
        Modifier.weight(1f).heightIn(min = 64.dp).padding(vertical = 5.dp).then(feedback.targetModifier)
            .selectable(selected = active, interactionSource = feedback.interactions, indication = null, role = Role.Tab,
                onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier.clip(CircleShape).background(if (active) palette.action else Color.Transparent)
                .then(feedback.indicationModifier).padding(horizontal = 18.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (active) palette.onAction else palette.muted)
        }
        Text(
            label,
            style = Type.micro.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
            color = if (active) palette.foreground else palette.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun sourceOf(entry: NavBackStackEntry?): String? {
    val destination = entry?.destination ?: return null
    return when {
        destination.hasRoute(HomeRoute::class) -> "home"
        destination.hasRoute(AlbumRoute::class) -> "album"
        destination.hasRoute(ArtistRoute::class) -> "artist"
        destination.hasRoute(PlaylistRoute::class) -> "playlist"
        destination.hasRoute(MixRoute::class) -> "mix:${entry.toRoute<MixRoute>().kind}"
        destination.hasRoute(GenreRoute::class) -> "genre"
        destination.hasRoute(FavoritesRoute::class) -> "favorites"
        destination.hasRoute(RecentRoute::class) -> "history"
        destination.hasRoute(SearchRoute::class) -> "search"
        destination.hasRoute(DownloadsRoute::class) -> "downloads"
        else -> null
    }
}
