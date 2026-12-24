// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.haptics.PlayerHaptic
import app.caimack.api.LibraryItem
import app.caimack.api.LibraryFolder
import app.caimack.api.LibraryChange
import app.caimack.audiobooks.Audiobook
import app.caimack.audiobooks.AudiobookCatalog
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SAVED_LIBRARY = "saved-library"
internal val libraryMutation = Mutex()

private data class CachedFavoriteCount(val total: Int, val downloadedTracks: Set<String>?)

@Composable
fun LibraryScreen(nav: NavController, initialFilter: String = "all", account: @Composable () -> Unit = {}) {
    val api = LocalContainer.current.api
    val loading: @Composable () -> Unit = { LibraryStatus(account) { Loading() } }
    val error: @Composable (() -> Unit) -> Unit = { retry -> LibraryStatus(account) { Failure(retry) } }
    Load(LIBRARY_FOLDERS, { api.libraryFolders() }, loading = loading, error = error, tabContent = true) { folders ->
        Load(LIBRARY_ORDER, { api.libraryOrder() }, loading = loading, error = error, tabContent = true) { order ->
            LibraryBrowser(nav, folders, order, initialFilter, account)
        }
    }
}

@Composable
private fun LibraryStatus(account: @Composable () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PageTitle(stringResource(R.string.nav_library)) }
            account()
        }
        content()
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LibraryBrowser(nav: NavController, folders: List<LibraryFolder>, order: Map<String, List<String>>, initialFilter: String = "all", account: @Composable () -> Unit = {}) {
    val container = LocalContainer.current
    val remote = LocalRemote.current
    val local = LocalOfflineLibrary.current
    val api = catalogApi()
    val palette = LocalPalette.current
    var selectedFilter by rememberSaveable { mutableStateOf(initialFilter) }
    val audiobookCatalog = browsingAudiobooks()
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val filter = if (!audiobooksEnabled && selectedFilter == "audiobook") "all" else selectedFilter
    val savedBooks = remember(audiobooksEnabled, audiobookCatalog.books) {
        if (audiobooksEnabled) audiobookCatalog.books.filter { it.saved } else emptyList()
    }
    var downloadedOnly by rememberSaveable { mutableStateOf(false) }
    val available = LocalAvailableCollections.current
    val availableTracks = LocalAvailableTracks.current
    var search by rememberSaveable { mutableStateOf("") }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var searchBounds by remember { mutableStateOf<Rect?>(null) }
    var searchButtonBounds by remember { mutableStateOf<Rect?>(null) }
    var libraryOrigin by remember { mutableStateOf(Offset.Zero) }
    val dismissSearch by rememberUpdatedState { point: Offset ->
        if (searchExpanded && searchBounds?.contains(point + libraryOrigin) != true &&
            searchButtonBounds?.contains(point + libraryOrigin) != true) {
            focus.clearFocus()
            if (search.isBlank()) { search = ""; searchExpanded = false; keyboard?.hide() }
        }
    }
    val imeVisible = WindowInsets.isImeVisible
    var keyboardWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible, searchExpanded) {
        if (!searchExpanded) keyboardWasVisible = false
        else if (imeVisible) keyboardWasVisible = true
        else if (keyboardWasVisible) {
            keyboardWasVisible = false
            focus.clearFocus()
            if (search.isBlank()) { search = ""; searchExpanded = false }
        }
    }
    val downloadedTracks = availableTracks.takeIf { downloadedOnly }
    val favoriteCountKey = "library-favorite-count:$local:$downloadedOnly"
    var favoriteCount by remember(favoriteCountKey, downloadedTracks) {
        val cached = remote.cache[favoriteCountKey] as? CachedFavoriteCount
        mutableStateOf(cached?.takeIf { it.downloadedTracks == downloadedTracks }?.total)
    }
    val visible = LocalTabVisible.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(favoriteCountKey, downloadedTracks, visible, lifecycle) {
        if (!visible) return@LaunchedEffect
        if (favoriteCount != null) lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        try {
            val total = if (downloadedTracks != null) {
                collectionTracks { api.favorites(it, TRACK_PAGE_SIZE) }.count { it.id in downloadedTracks }
            } else api.favorites(1, 1).total
            remote.cache[favoriteCountKey] = CachedFavoriteCount(total, downloadedTracks)
            favoriteCount = total
        }
        catch (error: Exception) { if (error is CancellationException) throw error }
    }
    var sort by rememberSaveable { mutableStateOf("manual") }
    val alphabetical = sort == "name"
    var organizing by remember { mutableStateOf(false) }
    val snackbar = LocalSnackbar.current
    val failure = stringResource(R.string.collection_failed)
    val grid by container.appearance.libraryGrid.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var createMenu by remember { mutableStateOf(false) }
    var creatingFolder by remember { mutableStateOf(false) }
    var selectedFolder by rememberSaveable { mutableStateOf<String?>(null) }
    val currentFolder = folders.find { it.id == selectedFolder }
    val folderId = currentFolder?.id
    var parentDropBounds by remember(folderId) { mutableStateOf<Rect?>(null) }
    var parentDropActive by remember(folderId) { mutableStateOf(false) }
    BackHandler(currentFolder != null) { selectedFolder = currentFolder?.parentId }
    BackHandler(searchExpanded && !imeVisible) {
        focus.clearFocus(); search = ""; searchExpanded = false
    }
    val scope = rememberCoroutineScope()
    val query = search.trim()
    val downloadsTitle = stringResource(R.string.downloads_title)
    val showFavorites = (!downloadedOnly || (favoriteCount ?: 0) > 0) && folderId == null && (filter == "all" || filter == "playlist") && stringResource(R.string.nav_favorites).contains(query, ignoreCase = true)
    // Load already refreshes all three library requests on a tab switch.
    var refreshOnResume by remember(visible) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { refreshOnResume = true }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!local && refreshOnResume) scope.launch {
            libraryMutation.withLock {
                try {
                    remote.refreshLibrary(container.api)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // Load retains cached content and exposes retry on the initial failure.
                }
            }
        }
        refreshOnResume = false
    }
    if (creating) PlaylistDialog(stringResource(R.string.playlist_new), onDismiss = { creating = false }) { changes ->
        val created = container.api.createPlaylist(changes)
        if (folderId != null) container.api.organizeLibrary(LibraryChange("moveItem", created.id, kind = "playlist", folderId = folderId))
        remote.cache.remove("playlists:mine")
        remote.cache.remove(SAVED_LIBRARY)
        withContext(Dispatchers.Main) {
            creating = false
            nav.navigate(PlaylistRoute(created.id))
        }
    }
    if (creatingFolder) LibraryFolderEditor(parentId = folderId) { creatingFolder = false }
    Column(Modifier.fillMaxSize().onGloballyPositioned { libraryOrigin = it.positionInRoot() }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                dismissSearch(down.position)
            }
        }) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (currentFolder != null) {
                IconButton(
                    onClick = { selectedFolder = currentFolder.parentId },
                    modifier = Modifier.onGloballyPositioned { parentDropBounds = it.boundsInRoot() },
                ) {
                    Icon(Lucide.ArrowLeft, stringResource(R.string.folders_up),
                        tint = if (parentDropActive) palette.primary else LocalContentColor.current)
                }
            }
            Text(currentFolder?.name ?: stringResource(R.string.nav_library), style = Type.title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (currentFolder != null) LibraryFolderMenu(currentFolder, folders)
            IconButton(
                onClick = {
                    if (searchExpanded && search.isBlank()) {
                        focus.clearFocus(); keyboard?.hide(); search = ""; searchExpanded = false
                    } else if (searchExpanded) { searchFocus.requestFocus(); keyboard?.show() }
                    else searchExpanded = true
                },
                modifier = Modifier.onGloballyPositioned { searchButtonBounds = it.boundsInRoot() }
                    .semantics { selected = searchExpanded },
            ) { Icon(Lucide.Search, stringResource(R.string.collection_search), tint = if (searchExpanded) palette.primary else palette.foreground) }
            if (!local) Box {
                IconButton(onClick = { createMenu = true }) { Icon(Lucide.Plus, stringResource(R.string.folders_create)) }
                DropdownMenu(createMenu, onDismissRequest = { createMenu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.playlist_new)) }, onClick = { createMenu = false; creating = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.folders_new)) }, leadingIcon = { Icon(Lucide.Folder, null) }, onClick = { createMenu = false; creatingFolder = true })
                }
            }
            account()
        }
        AnimatedVisibility(searchExpanded,
            enter = expandVertically(tween(220)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(120)),
        ) {
            var hadFocus by remember { mutableStateOf(false) }
            LaunchedEffect(searchExpanded) {
                if (searchExpanded) { searchFocus.requestFocus(); keyboard?.show() }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                .onGloballyPositioned { searchBounds = it.boundsInRoot() }) {
                SearchInput(search, {
                    search = it
                    if (it.isBlank() && !searchFocused) { search = ""; searchExpanded = false }
                }, stringResource(R.string.collection_search),
                    focusRequester = searchFocus,
                    onFocusChange = { focused ->
                        searchFocused = focused
                        if (focused) hadFocus = true
                        else if (hadFocus && search.isBlank()) { search = ""; searchExpanded = false }
                    },
                )
            }
        }
        LibraryFilters(filter, downloadedOnly, audiobooksEnabled, { selectedFilter = it }, { downloadedOnly = it })
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(Radius.row).clickable {
                    sort = when (sort) { "manual" -> "recent"; "recent" -> "name"; else -> "manual" }
                }.padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Lucide.ListFilter, null, tint = palette.muted, modifier = Modifier.size(20.dp))
                Text(stringResource(when (sort) {
                    "name" -> R.string.collection_name
                    "recent" -> R.string.collection_recent
                    else -> R.string.collection_manual
                }), style = Type.tiny, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = { nav.navigate(RecentRoute(downloadedOnly)) }) {
                Icon(Lucide.History, null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.nav_recently_played), style = Type.tiny)
            }
            IconButton(onClick = { container.appearance.setLibraryGrid(!grid) }) { Icon(if (grid) Lucide.List else Lucide.LayoutGrid, stringResource(if (grid) R.string.collection_list else R.string.collection_grid)) }
        }
        Load(SAVED_LIBRARY, { api.savedLibrary() }, tabContent = true) { library ->
            val libraryByKey = remember(library) { library.associateBy { "${it.kind}:${it.id}" } }
            val eligible = remember(library, downloadedOnly, available) {
                if (downloadedOnly) library.filter { (it.kind to it.id) in available } else library
            }
            val availableFolders = remember(eligible, folders, downloadedOnly) {
                if (downloadedOnly) libraryFolderAncestors(eligible, folders) else emptySet()
            }
            // Build the contents once per library change instead of scanning the catalog for every visible folder.
            val foldersByKey = remember(folders) { folders.associateBy { "folder:${it.id}" } }
            val itemsByFolder = remember(eligible, folders.isEmpty()) {
                if (folders.isEmpty()) emptyMap() else eligible.asSequence().filter { it.folderId != null }.groupBy { it.folderId }
            }
            val childCounts = remember(folders, downloadedOnly, availableFolders) {
                folders.asSequence().filter { !downloadedOnly || it.id in availableFolders }.groupingBy { it.parentId }.eachCount()
            }
            val shown = remember(eligible, folderId, filter, query) {
                eligible.filter { (query.isNotEmpty() || it.folderId == folderId) && (filter == "all" || it.kind == filter) &&
                    (query.isEmpty() || "${it.title} ${it.subtitle}".contains(query, ignoreCase = true)) }
            }
            val shownBooks = remember(savedBooks, filter, folderId, query, downloadedOnly, audiobookCatalog.downloaded) {
                if ((filter == "all" || filter == "audiobook") && (folderId == null || query.isNotEmpty())) {
                    savedBooks.filter { !downloadedOnly || it.id in audiobookCatalog.downloaded }.matchingAudiobooks(query)
                } else emptyList()
            }
            val booksByKey = remember(shownBooks) { shownBooks.associateBy { "audiobook:${it.id}" } }
            val shownFolders = remember(folders, filter, downloadedOnly, availableFolders, query, folderId, alphabetical) {
                val matches = folders.filter {
                    filter != "audiobook" && (!downloadedOnly || it.id in availableFolders) &&
                        (if (query.isEmpty()) it.parentId == folderId else it.name.contains(query, ignoreCase = true))
                }
                if (alphabetical) matches.sortedBy { it.name.lowercase() } else matches.sortedByDescending { it.createdAt }
            }
            val defaultKeys = remember(folderId, folders, library, savedBooks) {
                buildList {
                    if (folderId == null) {
                        add("favorites")
                        add("downloads")
                    }
                    addAll(folders.filter { it.parentId == folderId }.sortedByDescending { it.createdAt }.map { "folder:${it.id}" })
                    addAll(libraryItemKeys(library.filter { it.folderId == folderId }, savedBooks.takeIf { folderId == null }.orEmpty(), false))
                }
            }
            val fullOrder = remember(defaultKeys, order, folderId) {
                orderedLibraryKeys(defaultKeys, order[folderId ?: "root"].orEmpty())
            }
            val showDownloads = folderId == null && filter != "audiobook" && downloadsTitle.contains(query, ignoreCase = true)
            val manualOrder = sort == "manual" && query.isEmpty()
            val visibleKeys = remember(showFavorites, showDownloads, shownFolders, shown, shownBooks, alphabetical, manualOrder, fullOrder) {
                val keys = buildList {
                    if (showFavorites) add("favorites")
                    if (showDownloads) add("downloads")
                    addAll(shownFolders.map { "folder:${it.id}" })
                    if (manualOrder) {
                        shown.forEach { add("${it.kind}:${it.id}") }
                        shownBooks.forEach { add("audiobook:${it.id}") }
                    } else addAll(libraryItemKeys(shown, shownBooks, alphabetical))
                }
                if (manualOrder) fullOrder.filter(keys.toHashSet()::contains) else keys
            }
            suspend fun change(request: LibraryChange) {
                if (organizing) return
                organizing = true
                val previousSort = sort
                when (request.operation) {
                    "reorder" -> {
                        remote.update(LIBRARY_ORDER, order + ((folderId ?: "root") to request.order.orEmpty()))
                        sort = "manual"
                    }
                    "moveItem" -> remote.update(SAVED_LIBRARY, library.map {
                        if (it.id == request.id && it.kind == request.kind) it.copy(folderId = request.folderId) else it
                    })
                    "moveFolder" -> remote.update(LIBRARY_FOLDERS, folders.map {
                        if (it.id == request.id) it.copy(parentId = request.folderId) else it
                    })
                }
                run {
                    var committed = false
                    try {
                        libraryMutation.withLock {
                            container.api.organizeLibrary(request)
                            committed = true
                            remote.refreshLibrary(container.api)
                        }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (!committed) {
                            when (request.operation) {
                                "reorder" -> { remote.update(LIBRARY_ORDER, order); sort = previousSort }
                                "moveItem" -> remote.update(SAVED_LIBRARY, library)
                                "moveFolder" -> remote.update(LIBRARY_FOLDERS, folders)
                            }
                        }
                        snackbar.showSnackbar(failure)
                    } finally { organizing = false }
                }
            }
            val width = LocalConfiguration.current.screenWidthDp.dp
            val density = LocalLibraryDensity.current
            val twoColumns = !grid || ((width - 32.dp + density.gap) / (density.cardWidth + density.gap)).toInt() == 2
            val pairShortcuts = twoColumns && width >= 380.dp * LocalDensity.current.fontScale &&
                visibleKeys.take(2).toSet() == setOf("favorites", "downloads")
            LibraryDragGrid(
                pairShortcuts = pairShortcuts && !grid,
                keys = visibleKeys,
                grid = grid, enabled = !local && !organizing && query.isEmpty(), scopeKey = "${folderId}:${filter}:${downloadedOnly}:${query}:${grid}",
                parentDropBounds = parentDropBounds,
                onParentDropActive = { parentDropActive = it },
                canDrop = { moving, target ->
                    val destination = if (target == "up") currentFolder?.parentId else target.removePrefix("folder:")
                    moving !in listOf("favorites", "downloads") &&
                        !moving.startsWith("audiobook:") &&
                        (target == "up" || target.startsWith("folder:")) &&
                        (!moving.startsWith("folder:") || folderTrail(folders, destination).none { "folder:${it.id}" == moving })
                },
                onFolder = { moving, target ->
                    val kind = moving.substringBefore(':')
                    val destination = if (target == "up") currentFolder?.parentId else target.substringAfter(':')
                    change(LibraryChange(if (kind == "folder") "moveFolder" else "moveItem", moving.substringAfter(':'),
                        kind = kind.takeIf { it != "folder" }, folderId = destination))
                },
                onOrder = { moved ->
                    val base = if (sort == "manual") fullOrder else orderedLibraryKeys(defaultKeys, visibleKeys)
                    change(LibraryChange("reorder", folderId = folderId, order = mergeVisibleLibraryOrder(base, moved)))
                },
                empty = {
                    if (showFavorites) Text(stringResource(R.string.collection_hint), style = Type.small, color = LocalPalette.current.muted, modifier = Modifier.padding(24.dp))
                    else Empty(stringResource(when {
                        query.isNotEmpty() -> R.string.collection_no_results
                        currentFolder != null -> R.string.collection_empty
                        filter == "album" -> R.string.collection_empty_albums
                        filter == "artist" -> R.string.collection_empty_artists
                        filter == "playlist" -> R.string.collection_empty_playlists
                        filter == "audiobook" -> R.string.audiobook_empty_saved
                        else -> R.string.collection_empty
                    }), stringResource(if (currentFolder != null) R.string.folders_empty_hint else R.string.collection_hint))
                },
            ) { key ->
                when (key) {
                    "favorites" -> LibraryEntry(stringResource(R.string.nav_favorites), stringResource(R.string.playlists_kind), Lucide.Heart,
                        grid = grid, paired = pairShortcuts, first = key == visibleKeys.first(), details = favoriteCount?.let { pluralStringResource(R.plurals.count_tracks, it, it) },
                        reserveDetailsSpace = true,
                    ) { nav.navigate(FavoritesRoute(downloadedOnly)) }
                    "downloads" -> {
                        val count = LocalAvailableTracks.current.size
                        LibraryEntry(downloadsTitle, pluralStringResource(R.plurals.count_tracks, count, count), Lucide.Download,
                            grid = grid, paired = pairShortcuts, first = key == visibleKeys.first()) { nav.navigate(DownloadsRoute) }
                    }
                    else -> if (key.startsWith("folder:")) {
                        foldersByKey[key]?.let { folder ->
                            val items = itemsByFolder[folder.id].orEmpty()
                            val childCount = childCounts[folder.id] ?: 0
                            LibraryFolderView(folder, folders, items, order[folder.id].orEmpty(), childCount, grid) { selectedFolder = folder.id }
                        }
                    } else if (key.startsWith("audiobook:")) {
                        booksByKey[key]?.let { book ->
                            LibraryAudiobookCard(book, audiobookCatalog, grid) { nav.navigate(AudiobookRoute(book.id)) }
                        }
                    } else libraryByKey[key]?.let { item -> LibraryItemView(item, library, folders, nav, grid, downloadedOnly) }
                }
            }
        }
    }
}

private data class LibraryEntryOrder(val key: String, val title: String, val savedAtMs: Long)

private fun libraryItemKeys(items: List<LibraryItem>, books: List<Audiobook>, alphabetical: Boolean): List<String> {
    val entries = ArrayList<LibraryEntryOrder>(items.size + books.size)
    for (item in items) {
        entries += LibraryEntryOrder("${item.kind}:${item.id}", if (alphabetical) item.title.lowercase() else "",
            if (alphabetical) 0L else Instant.parse(item.savedAt).toEpochMilli())
    }
    for (book in books) {
        entries += LibraryEntryOrder("audiobook:${book.id}", if (alphabetical) book.title.lowercase() else "", book.savedAtMs ?: 0L)
    }
    if (alphabetical) entries.sortBy { it.title } else entries.sortByDescending { it.savedAtMs }
    return entries.map { it.key }
}

@Composable
private fun LibraryAudiobookCard(book: Audiobook, catalog: AudiobookCatalog, grid: Boolean, open: () -> Unit) {
    val cover = audiobookCover(book)
    val subtitle = listOfNotNull(
        stringResource(R.string.audiobook_kind), book.author,
        book.narrator?.let { stringResource(R.string.audiobook_narrator, it) },
    ).joinToString(" · ")
    Card(book.title, subtitle, open, toneUrl = cover, list = !grid, details = bookTime(book.durationMs),
        menu = { BookMenu(book, catalog) },
    ) { Cover(cover, book.title, it, book = true) }
}

@Composable
private fun LibraryItemView(item: LibraryItem, library: List<LibraryItem>, folders: List<LibraryFolder>, nav: NavController, grid: Boolean, downloadedOnly: Boolean, modifier: Modifier = Modifier) {
    val local = LocalOfflineLibrary.current
    val container = LocalContainer.current
    val downloaded = LocalAvailableCollections.current[item.kind to item.id] ?: 0
    val hasAudio = downloaded > 0
    val availability = Modifier.alpha(if (local && !hasAudio) 0.45f else 1f)
    val media = container.media
    val url = when (item.kind) {
        "album" -> media.cover(item.id, null, item.hasImage, small = true)
        "artist" -> media.artistImage(item.id, item.hasImage, small = true)
        else -> media.playlistCover(item.id, item.hasImage, item.coverTrackId, true)
    }
    val kind = stringResource(when (item.kind) { "album" -> R.string.albums_kind; "artist" -> R.string.artists_kind; else -> R.string.playlists_kind })
    val open = {
        when (item.kind) {
            "album" -> nav.navigate(AlbumRoute(item.id, downloadedOnly))
            "artist" -> nav.navigate(ArtistRoute(item.id, downloadedOnly))
            else -> nav.navigate(PlaylistRoute(item.id, downloadedOnly))
        }
    }
    val details = listOfNotNull(
        item.trackCount?.let { total ->
            if (hasAudio && total >= downloaded && (downloadedOnly || downloaded < total))
                stringResource(R.string.downloads_count_of, downloaded, total)
            else pluralStringResource(R.plurals.count_tracks, total, total)
        },
        item.albumCount?.takeIf { item.kind == "artist" }?.let { pluralStringResource(R.plurals.count_albums, it, it) },
        item.durationSeconds?.takeIf { item.kind != "artist" && it > 0 && !downloadedOnly }?.let { durationOf(it) },
    ).joinToString(" · ")
    Card(item.title, listOfNotNull(kind, item.subtitle.takeIf { it.isNotBlank() }, item.year?.toString()).joinToString(" · "), open,
        modifier = modifier.then(availability), round = item.kind == "artist", toneUrl = url,
        list = !grid, details = details,
        menu = if (local) null else { { LibraryItemMenu(item, library, folders) } },
    ) {
        if (item.kind == "playlist") PlaylistArtwork(url, item.coverTracks.takeUnless { item.hasImage }, item.title, it)
        else Cover(url, item.title, it, round = item.kind == "artist", fadeIn = false)
    }

}

@Composable
private fun LibraryItemMenu(item: LibraryItem, library: List<LibraryItem>, folders: List<LibraryFolder>) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    var moving by remember(item.id) { mutableStateOf(false) }
    if (moving) LibraryMoveDialog(item.id, item.kind, item.folderId, folders) { moving = false }
    Box {
        IconAction(Lucide.EllipsisVertical, stringResource(R.string.menu_more), tint = LocalPalette.current.muted, size = 20) {
            expanded = true
        }
        if (expanded) DropdownMenu(expanded = true, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.folders_move)) }, leadingIcon = { Icon(Lucide.Folder, null) }, onClick = { expanded = false; moving = true })
            LibraryToggle(item.kind, item.id, library, menu = true, onChanged = { expanded = false })
        }
    }
}

@Composable
internal fun LibrarySaveButton(kind: String, id: String) {
    if (LocalOfflineLibrary.current) return
    val api = LocalContainer.current.api
    val remote = LocalRemote.current
    @Suppress("UNCHECKED_CAST")
    var library by remember(remote) { mutableStateOf(remote.cache[SAVED_LIBRARY] as? List<LibraryItem>) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(remote) {
        remote.updates.collect { (key, value) ->
            if (key == SAVED_LIBRARY) {
                @Suppress("UNCHECKED_CAST")
                library = value as List<LibraryItem>
            }
        }
    }
    LaunchedEffect(remote, attempt) {
        failed = false
        try {
            libraryMutation.withLock { remote.update(SAVED_LIBRARY, api.savedLibrary()) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            failed = true
        }
    }
    val loaded = library
    if (loaded != null) LibraryToggle(kind, id, loaded)
    else IconButton(onClick = { attempt++ }, enabled = failed) {
        Icon(Lucide.CirclePlus, stringResource(if (failed) R.string.action_try_again else R.string.collection_add), tint = LocalPalette.current.faint)
    }
}

@Composable
private fun LibraryToggle(kind: String, id: String, library: List<LibraryItem>, modifier: Modifier = Modifier, menu: Boolean = false, onChanged: () -> Unit = {}) {
    val container = LocalContainer.current
    val remote = LocalRemote.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    var pending by remember(kind, id) { mutableStateOf(false) }
    val saved = library.any { it.kind == kind && it.id == id }
    val failure = stringResource(R.string.collection_failed)
    val label = stringResource(if (saved) R.string.collection_remove else R.string.collection_add)
    val toggle = hapticClick(PlayerHaptic.Button) {
        scope.launch {
            pending = true
            try {
                libraryMutation.withLock {
                    if (saved) container.api.removeLibraryItem(kind, id) else container.api.saveLibraryItem(kind, id)
                    remote.update(SAVED_LIBRARY, container.api.savedLibrary())
                    onChanged()
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                snackbar.showSnackbar(failure)
            } finally { pending = false }
        }
    }
    val icon: @Composable () -> Unit = { LibrarySaveIcon(saved, label) }
    if (menu) DropdownMenuItem(
        text = { Text(label) }, leadingIcon = icon, enabled = !pending, onClick = toggle,
    ) else IconButton(onClick = toggle, enabled = !pending, modifier = modifier.semantics { selected = saved }) { icon() }
}

@Composable
internal fun LibraryEntry(
    title: String,
    hint: String?,
    icon: ImageVector,
    grid: Boolean = false,
    details: String? = null,
    reserveDetailsSpace: Boolean = false,
    paired: Boolean = false,
    first: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val accent = if (icon == Lucide.Download) palette.success else palette.primary
    if (paired) {
        val margin = if (grid) Modifier else Modifier.padding(
            start = if (first) 16.dp else 5.dp, end = if (first) 5.dp else 16.dp,
            top = 6.dp, bottom = 10.dp,
        )
        Row(
            Modifier.fillMaxWidth().then(margin)
                .clip(Radius.panel).background(accent.copy(alpha = 0.12f))
                .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, null, tint = accent, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.track, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (reserveDetailsSpace) details.orEmpty() else hint.orEmpty(),
                    style = Type.tiny, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }
    Card(title, hint.orEmpty(), onClick, list = !grid, details = details, reserveDetailsSpace = reserveDetailsSpace) { modifier ->
        Box(modifier.clip(if (grid) Radius.panel else Radius.row).background(
            if (icon == Lucide.Download) palette.success.copy(alpha = 0.14f) else palette.primarySoft
        ), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = accent, modifier = Modifier.size(if (grid) 34.dp else 26.dp))
        }
    }
}

@Composable
internal fun LibraryFilters(filter: String, downloadedOnly: Boolean, audiobooksEnabled: Boolean, onFilter: (String) -> Unit, onDownloaded: (Boolean) -> Unit) {
    val downloadedChip: LazyListScope.() -> Unit = {
        item(key = "downloaded") {
            CategoryFilter(R.string.collection_downloaded, downloadedOnly, Modifier.animateItem()) { onDownloaded(!downloadedOnly) }
        }
    }
    CategoryFilterRow(filter to downloadedOnly, filter != "all" || downloadedOnly, { onFilter("all"); onDownloaded(false) }) {
        if (downloadedOnly) downloadedChip()
        val categories = listOf(
            "playlist" to R.string.nav_playlists, "album" to R.string.nav_albums,
            "artist" to R.string.nav_artists, "audiobook" to R.string.nav_audiobooks,
        )
        items(categories.filter { (filter == "all" || it.first == filter) && (audiobooksEnabled || it.first != "audiobook") }, key = { it.first }) { (kind, label) ->
            CategoryFilter(label, filter == kind) { onFilter(if (filter == kind) "all" else kind) }
        }
        if (!downloadedOnly) downloadedChip()
    }
}
