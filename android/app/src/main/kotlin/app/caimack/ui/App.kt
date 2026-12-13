// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import androidx.navigation.NavController
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.caimack.R
import app.caimack.api.Track
import app.caimack.api.PlaybackCollection
import app.caimack.api.User
import app.caimack.audiobooks.Audiobook
import app.caimack.playback.PlayerState
import kotlin.reflect.KClass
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

internal fun NavDestination.primaryTabIndex(): Int = tabs.indexOfFirst { hasRoute(it.type) }

private const val RESELECT = "tab-reselection"

@Composable
private fun NavBackStackEntry.reselection(): Int =
    savedStateHandle.getStateFlow(RESELECT, 0).collectAsStateWithLifecycle().value

internal fun NavController.openSection(route: Any) {
    // Settings belongs to the account, not to a tab's saved navigation history.
    var closingSettings = false
    while (currentDestination?.let { it.hasRoute(SettingsRoute::class) || it.hasRoute(SettingsSectionRoute::class) || it.hasRoute(ListeningRoute::class) } == true) {
        closingSettings = true
        if (!popBackStack()) break
    }
    val root = when {
        currentDestination?.hasRoute(route::class) == true -> currentBackStackEntry
        currentDestination?.primaryTabIndex() == -1 -> runCatching { getBackStackEntry(route::class) }.getOrNull()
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
}

@Composable
fun App(user: User, dark: Boolean, colorway: Colorway) {
    val container = LocalContainer.current
    val playbackState = container.player.state.collectAsStateWithLifecycle()
    val playback by playbackState
    val sync by container.syncStore.status.collectAsStateWithLifecycle()
    val librarySync by remember(container) { derivedStateOf { sync.enabled && container.syncStore.active } }
    val audiobookPlayback by container.audiobookPlayback.state.collectAsStateWithLifecycle()
    val audiobookCatalog by container.audiobookStore.state.collectAsStateWithLifecycle()
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val activeAudiobook by remember(container) {
        derivedStateOf { if (audiobooksEnabled) audiobookCatalog.books.firstOrNull { it.id == audiobookPlayback?.bookId } else null }
    }
    val bookCover = audiobookCover(activeAudiobook)
    val toneEnabled by container.appearance.coverTone.collectAsStateWithLifecycle()
    val artworkRevision by container.downloadedCatalog.revision.collectAsStateWithLifecycle()
    val syncArtworkRevision by container.syncStore.artworkRevision.collectAsStateWithLifecycle()
    val resolveArtwork = remember(container, user.id) { container::cachedArtwork }
    CompositionLocalProvider(
        LocalRowPlayback provides playbackState,
        LocalLibrarySync provides librarySync,
        LocalArtworkRevision provides (artworkRevision + syncArtworkRevision),
        LocalArtworkResolver provides resolveArtwork,
        LocalUiHaptics provides rememberPlayerHaptics(),
    ) {
        val adaptive = colorway == Colorway.Cover
        val cover = if (toneEnabled || adaptive) {
            if (activeAudiobook != null) bookCover else playback.current?.let { trackCover(it) }
        } else null
        val loadedTone = rememberLoadedPlayerTone(cover)
        val palette = if (adaptive) {
            rememberCoverPalette(dark, cover, loadedTone)
        } else {
            paletteOf(colorway, dark)
        }
        CaimackTheme(dark = dark, colorway = colorway, palette = palette) {
            Surface(Modifier.fillMaxSize()) {
                AppContent(user, playback, activeAudiobook, bookCover, toneEnabled, loadedTone.takeIf { toneEnabled })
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
    bookCover: String?,
    toneEnabled: Boolean,
    loadedTone: LoadedPlayerTone?,
) {
    val palette = LocalPalette.current
    val container = LocalContainer.current
    val nav = rememberNavController()
    val destination = nav.currentBackStackEntryAsState().value?.destination
    val collectionPage = destination?.let { it.hasRoute<AlbumRoute>() || it.hasRoute<PlaylistRoute>() } == true
    val searchPage = destination?.hasRoute<SearchRoute>() == true
    LaunchedEffect(destination) {
        if (destination != null && (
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
    val snackbar = remember { SnackbarHostState() }
    var account by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val openAccount = hapticClick(PlayerHaptic.Button) {
        focus.clearFocus()
        account = true
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val offlineLibrary by container.libraryCache.offline.collectAsStateWithLifecycle()
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val audiobookPlayback by container.audiobookPlayback.state.collectAsStateWithLifecycle()
    val openAudiobook by container.audiobookPlayback.openFromNotification.collectAsStateWithLifecycle()
    val bookPlayback = audiobookPlayback?.takeIf { it.bookId == activeAudiobook?.id }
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
                downloadedOnly = downloadedOnly)
        }
    }
    val play: (List<Track>, Int) -> Unit = { tracks, index -> playTracks(tracks, index, false) }
    val playDownloads: (List<Track>, Int) -> Unit = { tracks, index -> playTracks(tracks, index, true) }

    val hasPlayback = bookPlayback != null || playback.current != null
    val full = expanded && hasPlayback
    val libraryDensity by container.appearance.libraryDensity.collectAsStateWithLifecycle()

    val colorway = LocalColorway.current
    val tone = loadedTone?.tone?.let { CoverTone(it.hue, it.chroma) }
    val toneTarget = if (colorway == Colorway.Graphite && palette.dark) Color.Transparent else tone?.color(palette, colorway) ?: Color.Transparent
    val motion = playerMotionEnabled()
    val nowPlayingTone by animateColorAsState(toneTarget, tween(if (motion) 900 else 0), label = "tone")

    LaunchedEffect(Unit) { container.player.connect() }

    LaunchedEffect(hasPlayback) {
        if (!hasPlayback) expanded = false
    }

    LaunchedEffect(user.id) {
        runCatching { withNetworkRetries { container.api.settings() } }.onSuccess { container.settings.value = it }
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
        LocalNowPlayingCoverTone provides loadedTone,
        LocalToneEnabled provides toneEnabled,
        LocalSnackbar provides snackbar,
    ) {
    SettingsDrawer(
        open = account,
        onClose = { account = false },
        menu = {
            SettingsMenu(user, onClose = { focus.clearFocus(); account = false }, onSignOut = {
                account = false
                Remote.cache.clear()
                container.audiobookPlayback.pauseForMusic()
                container.player.stop()
                scope.launch { container.session.logout() }
            })
        },
    ) {
    PlayerScaffold(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .then(if (full) Modifier.clearAndSetSemantics {} else Modifier),
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                Snackbar(
                    snackbarData = data,
                    shape = Radius.panel,
                    containerColor = palette.raised,
                    contentColor = palette.foreground,
                    actionColor = palette.primary,
                    dismissActionContentColor = palette.muted,
                )
            }
        },
        topBar = {
            Column {
                if (!collectionPage) Header(nav, user, onBack = { nav.popBackStack() }, onAccount = openAccount)
                if (appUpdate.showBanner) {
                    Box(if (collectionPage) Modifier.statusBarsPadding() else Modifier) {
                        UpdateBanner(appUpdate, onDetails = { updateDetails = true }, onDismiss = { container.updates.dismiss() })
                    }
                }
            }
        },
        bottomBar = {
            BottomBar(nav)
        },
        miniPlayer = {
            if (activeAudiobook != null && bookPlayback != null) {
                AudiobookMiniPlayer(activeAudiobook, bookPlayback, bookCover,
                    onOpen = { expanded = true })
            } else MiniPlayer(playback) { expanded = true }
        },
    ) { padding ->
        AppNavHost(
            nav,
            modifier = Modifier.padding(padding)
                .consumeWindowInsets(PaddingValues(
                    top = if (collectionPage) padding.calculateTopPadding() else 0.dp,
                    bottom = if (searchPage) padding.calculateBottomPadding() else 0.dp,
                ))
                .fillMaxSize().background(palette.background),
        ) {
            composable<HomeRoute> { entry ->
                key(entry.reselection()) {
                    var category by rememberSaveable { mutableStateOf("all") }
                    var downloads by rememberSaveable { mutableStateOf(false) }
                    HomeScreen(nav, category, downloads) { selected, downloaded ->
                        category = selected
                        downloads = downloaded
                    }
                }
            }
            composable<SearchRoute> { SearchScreen(nav, play, it.toRoute<SearchRoute>().initialCategory(), it.reselection()) }
            composable<LibraryRoute> { entry -> key(entry.reselection()) { LibraryScreen(nav) } }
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

    AnimatedVisibility(
        full,
        enter = slideInVertically(tween(if (motion) NOW_PLAYING_TRANSITION_MS else 0, easing = FastOutSlowInEasing)) { it },
        exit = slideOutVertically(tween(if (motion) NOW_PLAYING_TRANSITION_MS else 0, easing = FastOutSlowInEasing)) { it },
    ) {
        CompositionLocalProvider(LocalFullPlayerVisibility provides this) {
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
        Modifier.fillMaxWidth().clip(Radius.row).clickable(enabled = enabled, onClick = hapticClick(PlayerHaptic.Button, onClick)).padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = tint)
        Text(label, style = Type.small.copy(fontWeight = FontWeight.Medium), color = tint)
    }
}

@Composable
private fun Header(nav: NavController, user: User, onBack: () -> Unit, onAccount: () -> Unit) {
    val palette = LocalPalette.current
    val entry = nav.currentBackStackEntryAsState().value
    val destination = entry?.destination
    val listening = entry?.takeIf { destination?.hasRoute(ListeningRoute::class) == true }?.toRoute<ListeningRoute>()
    val settingsCategory = entry?.takeIf { destination?.hasRoute(SettingsSectionRoute::class) == true }
        ?.toRoute<SettingsSectionRoute>()?.section?.let(SettingsCategory::of)
    val isSettings = destination?.let { it.hasRoute(SettingsRoute::class) || it.hasRoute(SettingsSectionRoute::class) || it.hasRoute(ListeningRoute::class) } == true
    val showBack = isSettings || (tabs.none { destination?.hasRoute(it.type) == true } && destination != null)

    Column(Modifier.background(palette.background).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = if (showBack) 4.dp else 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) {
                IconButton(onClick = onBack) {
                    Icon(Lucide.ArrowLeft, stringResource(R.string.nav_back), tint = palette.foreground)
                }
            } else {
                BrandMark(palette.foreground, palette.primary, Modifier.size(28.dp))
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
                Box(Modifier.padding(start = 8.dp).weight(1f)) {
                    BrandWordmark(palette.foreground, Modifier.width(127.dp).height(24.dp))
                }
            }
            if (listening != null) {
                androidx.compose.foundation.layout.Spacer(Modifier.width(48.dp))
            } else AccountButton(user, onAccount)
        }
        HorizontalDivider(color = palette.border)
    }
}

@Composable
private fun AccountButton(user: User, onAccount: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = stringResource(R.string.nav_account), onClick = onAccount),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(palette.raised), contentAlignment = Alignment.Center) {
            Text(user.username.take(1).uppercase(), style = Type.tiny.copy(fontWeight = FontWeight.SemiBold))
        }
    }
}

@Composable
internal fun BottomBar(nav: NavController) {
    val palette = LocalPalette.current
    val focus = LocalFocusManager.current
    val entry by nav.currentBackStackEntryAsState()
    val section = remember(entry) {
        entry?.destination?.takeIf { it.primaryTabIndex() >= 0 } ?: tabs.asReversed().firstNotNullOfOrNull { tab ->
            runCatching { nav.getBackStackEntry(tab.type).destination }.getOrNull()
        }
    }
    Column(Modifier.background(palette.card).navigationBarsPadding()) {
        HorizontalDivider(color = palette.border)
        Row(Modifier.fillMaxWidth().height(62.dp).selectableGroup()) {
            tabs.forEach { tab ->
                val active = section?.hasRoute(tab.type) == true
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
        Modifier.weight(1f).fillMaxSize().then(feedback.targetModifier)
            .selectable(selected = active, interactionSource = feedback.interactions, indication = null, role = Role.Tab,
                onClick = if (active) onClick else hapticClick(PlayerHaptic.Selection, onClick)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier.clip(CircleShape).background(if (active) palette.primarySoft else Color.Transparent)
                .then(feedback.indicationModifier).padding(horizontal = 18.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (active) palette.primary else palette.muted)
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
