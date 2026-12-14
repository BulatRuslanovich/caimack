// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.WindowInsets
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.api.SearchResults
import app.caimack.api.Track
import app.caimack.audiobooks.Audiobook
import app.caimack.audiobooks.AudiobookCatalog
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val LIMIT = 25
private const val PREVIEW = 5

enum class SearchCategory(val label: Int) {
    Tracks(R.string.nav_tracks),
    Audiobooks(R.string.nav_audiobooks),
    Albums(R.string.nav_albums),
    Artists(R.string.nav_artists),
    Playlists(R.string.nav_playlists),
    Genres(R.string.nav_genres),
}

@Composable
internal fun SearchCategoryFilters(category: SearchCategory?, audiobooksEnabled: Boolean = true, onCategory: (SearchCategory?) -> Unit) {
    CategoryFilterRow(category, category != null, { onCategory(null) }) {
        val visible = category?.let(::listOf) ?: SearchCategory.entries.filter { audiobooksEnabled || it != SearchCategory.Audiobooks }
        items(visible, key = { it.name }) { item ->
            CategoryFilter(item.label, category == item) { onCategory(if (category == item) null else item) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    nav: NavController,
    play: (List<Track>, Int) -> Unit,
    initialCategory: SearchCategory? = null,
    reselection: Int = 0,
    account: @Composable () -> Unit = {},
) {
    val container = LocalContainer.current
    val offline = LocalOfflineLibrary.current
    val search = remember(container.accountKey, offline) { CatalogSearch(container.api) }
    val focus = LocalFocusManager.current
    var input by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf(initialCategory) }
    var inputFocused by remember { mutableStateOf(false) }
    val categoryState = key(reselection) { rememberSaveableStateHolder() }
    val catalog = browsingAudiobooks()
    val audiobooksEnabled by container.audiobooksEnabled.collectAsStateWithLifecycle()
    val selected = category.takeUnless { it == SearchCategory.Audiobooks && !audiobooksEnabled }
    val books = catalog.books.takeIf { audiobooksEnabled }.orEmpty()
    val bookMatches = remember(books, query) { books.matchingAudiobooks(query) }

    BackHandler(!WindowInsets.isImeVisible && (inputFocused || input.isNotEmpty() || selected != null)) {
        focus.clearFocus()
        if (input.isNotEmpty()) {
            input = ""
            query = ""
        } else category = null
    }

    LaunchedEffect(input) {
        delay(300)
        query = input.trim()
    }

    val open: (Any) -> Unit = { route ->
        focus.clearFocus()
        container.recentSearches.remember(query)
        nav.navigate(route)
    }
    val playFound: (List<Track>, Int) -> Unit = { tracks, index ->
        container.recentSearches.remember(query)
        focus.clearFocus()
        play(tracks, index)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        AnimatedVisibility(
            visible = !inputFocused,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { PageTitle(stringResource(R.string.nav_search)) }
                account()
            }
        }
        SearchInput(
            value = input,
            onValueChange = { input = it; if (it.isEmpty()) query = "" },
            label = stringResource(
                when {
                    selected == SearchCategory.Audiobooks -> R.string.search_audiobook_placeholder
                    audiobooksEnabled -> R.string.search_with_audiobooks_placeholder
                    else -> R.string.search_placeholder
                },
            ),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            onFocusChange = { inputFocused = it },
            onSearch = {
                query = input.trim()
                if (query.searchable()) container.recentSearches.remember(query)
            },
        )

        SearchCategoryFilters(selected, audiobooksEnabled) { category = it }

        if (query.isNotEmpty() && !query.searchable()) {
            Text(stringResource(R.string.search_one_more), Modifier.padding(16.dp),
                style = Type.small, color = LocalPalette.current.muted)
            return@Column
        }

        if (selected != null) {
            categoryState.SaveableStateProvider("$reselection:${selected.name}") {
                when (selected) {
                    SearchCategory.Tracks -> TracksScreen(query, playFound)
                    SearchCategory.Audiobooks -> AudiobookSearchResults(bookMatches, catalog, query, open)
                    SearchCategory.Albums -> AlbumsScreen(query, open)
                    SearchCategory.Artists -> ArtistsScreen(query, open)
                    SearchCategory.Playlists -> PlaylistsScreen(query, open)
                    SearchCategory.Genres -> GenresScreen(query, open)
                }
            }
            return@Column
        }

        if (query.isEmpty()) {
            val scroll = key(reselection) { rememberScrollState() }
            Column(Modifier.weight(1f).verticalScroll(scroll).padding(top = 24.dp, bottom = 24.dp + LocalMiniPlayerInset.current)) {
                RecentSearches { recent ->
                    input = recent
                    query = recent
                    focus.clearFocus()
                }
                BrowseGenres(open) { category = SearchCategory.Genres }
            }
            return@Column
        }

        val previewBooks = bookMatches.take(PREVIEW)
        Load(
            "search:$query",
            { search.find(query, LIMIT) },
            isEmpty = { it.isEmpty() && previewBooks.isEmpty() },
            empty = { Empty(stringResource(R.string.search_nothing_found)) },
            loading = {
                if (previewBooks.isEmpty()) Loading()
                else AllResults(SearchResults(), previewBooks, catalog, open, playFound)
            },
            error = { retry ->
                if (previewBooks.isEmpty()) Failure(retry)
                else AllResults(SearchResults(), previewBooks, catalog, open, playFound)
            },
        ) { results ->
            key(reselection, query) { AllResults(results, previewBooks, catalog, open, playFound) }
        }
    }
}

@Composable
private fun AllResults(
    matches: SearchResults,
    books: List<Audiobook>,
    catalog: AudiobookCatalog,
    open: (Any) -> Unit,
    play: (List<Track>, Int) -> Unit,
) {
    val palette = LocalPalette.current
    val media = LocalContainer.current.media
    val results = remember(matches) { matches.withoutTop() }
    val playlists = results.playlists.orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = playerContentPadding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        results.top?.let { top ->
            item {
                val (title, subtitle, url, round, open) = when {
                    top.artist != null -> TopRow(top.artist.name, stringResource(R.string.artists_kind), media.artistImage(top.artist.id, top.artist.hasImage, true), true) { open(ArtistRoute(top.artist.id)) }
                    top.album != null -> TopRow(top.album.title, top.album.artistName, media.albumCover(top.album, true), false) { open(AlbumRoute(top.album.id)) }
                    top.genre != null -> TopRow(top.genre.name, pluralStringResource(R.plurals.count_tracks, top.genre.trackCount, top.genre.trackCount), null, false) { open(GenreRoute(top.genre.id, top.genre.name)) }
                    top.track != null -> {
                        val album = top.track.albumTitle?.takeUnless { it == top.track.title }
                        val metadata = listOfNotNull(artistsOf(top.track), album).joinToString(" · ")
                        TopRow(top.track.title, metadata, trackCover(top.track), false) { play(listOf(top.track), 0) }
                    }
                    else -> return@item
                }
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp).fillMaxWidth().clip(Radius.panel).background(palette.cabinet).clickable(onClick = open).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Cover(url, title, Modifier.size(88.dp), round = round)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.search_top_result), style = Type.tiny, color = palette.primary)
                        Text(title, style = Type.section, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(subtitle, style = Type.small, color = palette.muted, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    if (top.track != null) {
                        Box(Modifier.size(38.dp).clip(CircleShape).background(palette.action), contentAlignment = Alignment.Center) {
                            Icon(Lucide.Play, null, tint = palette.onAction, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        if (results.tracks.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.nav_tracks)) }
            itemsIndexed(results.tracks.take(PREVIEW), key = { _, track -> "track-${track.id}" }) { _, track ->
                TrackRow(track, { play(matches.tracks, matches.tracks.indexOfFirst { it.id == track.id }) }, showAlbum = true)
            }
        }
        if (books.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.nav_audiobooks)) }
            items(books, key = { "book-${it.id}" }) { book ->
                BookRow(book, catalog) { open(AudiobookRoute(book.id)) }
            }
        }
        if (playlists.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SectionHeader(stringResource(R.string.nav_playlists))
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(playlists, key = { it.id }) { playlist ->
                            val cover = media.playlistCover(playlist.id, playlist.hasCover, playlist.coverTrackId, small = true)
                            val count = pluralStringResource(R.plurals.count_tracks, playlist.trackCount, playlist.trackCount)
                            Card(playlist.name, listOf(count, playlist.ownerName).filter(String::isNotBlank).joinToString(" · "),
                                { open(PlaylistRoute(playlist.id)) }, Modifier.width(116.dp), toneUrl = cover) {
                                PlaylistArtwork(cover, playlist.coverTracks.takeUnless { playlist.hasCover }, playlist.name, it)
                            }
                        }
                    }
                }
            }
        }
        if (results.albums.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SectionHeader(stringResource(R.string.nav_albums))
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(results.albums, key = { it.id }) { album ->
                            val cover = media.albumCover(album, true)
                            Card(album.title, album.artistName, { open(AlbumRoute(album.id)) }, Modifier.width(116.dp), toneUrl = cover) { Cover(cover, album.title, it) }
                        }
                    }
                }
            }
        }
        if (results.artists.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SectionHeader(stringResource(R.string.nav_artists))
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(results.artists, key = { it.id }) { artist ->
                            Card(artist.name, pluralStringResource(R.plurals.count_tracks, artist.trackCount, artist.trackCount), { open(ArtistRoute(artist.id)) }, Modifier.width(116.dp), round = true) {
                                Cover(media.artistImage(artist.id, artist.hasImage, true), artist.name, it, round = true)
                            }
                        }
                    }
                }
            }
        }
        if (results.genres.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.nav_genres)) }
            items(results.genres, key = { it.id }) { genre -> GenreRow(genre) { open(GenreRoute(genre.id, genre.name)) } }
        }
    }
}

@Composable
private fun AudiobookSearchResults(
    books: List<Audiobook>,
    catalog: AudiobookCatalog,
    query: String,
    open: (Any) -> Unit,
) {
    if (books.isEmpty()) {
        if (!catalog.ready) Loading()
        else Empty(stringResource(if (query.isBlank()) R.string.audiobook_empty else R.string.search_nothing_found))
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = playerContentPadding(top = 12.dp, bottom = 24.dp)) {
        items(books, key = { it.id }) { book ->
            BookRow(book, catalog) { open(AudiobookRoute(book.id)) }
        }
    }
}

private val SEARCH_WORD = Regex("[\\p{L}\\p{N}]+")

private fun searchWords(value: String) =
    SEARCH_WORD.findAll(Normalizer.normalize(value, Normalizer.Form.NFC).lowercase().replace('ё', 'е')).map { it.value }

internal fun List<Audiobook>.matchingAudiobooks(query: String): List<Audiobook> {
    if (query.isBlank()) return this
    val words = searchWords(query).toList()
    if (words.isEmpty()) return emptyList()
    return filter { book ->
        val fields = searchWords(listOfNotNull(book.title, book.author, book.narrator).joinToString(" ")).joinToString(" ")
        words.all(fields::contains)
    }
}

private data class TopRow(val title: String, val subtitle: String, val url: String?, val round: Boolean, val open: () -> Unit)

@Composable
private fun BrowseGenres(open: (Any) -> Unit, openAll: () -> Unit) {
    val container = LocalContainer.current
    Load("genres:preview", {
        val genres = container.api.genres()
        withContext(Dispatchers.Default) { previewGenres(genres) }
    }, tabContent = true, isEmpty = { it.isEmpty() }, empty = { Empty(stringResource(R.string.search_browse_empty), stringResource(R.string.search_browse_empty_hint)) }) { genres ->
        val palette = LocalPalette.current
        val columns = if (LocalDensity.current.fontScale >= 1.6f) 1 else 2
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.search_browse_genres), style = Type.section)
            genres.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { genre ->
                        Column(Modifier.weight(1f).heightIn(min = 112.dp).clip(Radius.row).background(palette.card)
                            .clickable { open(GenreRoute(genre.id, genre.name)) }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(genreTitle(genre.name), style = Type.body.copy(fontWeight = FontWeight.SemiBold))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(pluralStringResource(R.plurals.count_tracks, genre.trackCount, genre.trackCount), style = Type.tiny, color = palette.muted, modifier = Modifier.weight(1f))
                                Cover(genre.coverAlbumIds.firstOrNull()?.let { container.media.cover(it, null, true, small = true) }, genre.name, Modifier.size(48.dp))
                            }
                        }
                    }
                    if (columns == 2 && row.size == 1) Box(Modifier.weight(1f))
                }
            }
            androidx.compose.material3.TextButton(onClick = openAll) {
                Text(stringResource(R.string.search_all_genres), color = LocalPalette.current.primary)
            }
        }
    }
}

@Composable
private fun RecentSearches(onPick: (String) -> Unit) {
    val palette = LocalPalette.current
    val recent = LocalContainer.current.recentSearches
    val queries by recent.queries.collectAsState()
    if (queries.isEmpty()) return

    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.search_recent), style = Type.section, modifier = Modifier.weight(1f))
            Text(
                stringResource(R.string.queue_clear),
                style = Type.small.copy(fontWeight = FontWeight.Medium),
                color = palette.muted,
                modifier = Modifier.clip(CircleShape).clickable { recent.clear() }.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            queries.forEach { query ->
                Row(Modifier.clip(CircleShape).background(palette.raised), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        query,
                        style = Type.small.copy(fontWeight = FontWeight.Medium),
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 220.dp).clickable { onPick(query) }.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                    )
                    Icon(
                        Lucide.X,
                        stringResource(R.string.search_forget, query),
                        tint = palette.faint,
                        modifier = Modifier.clip(CircleShape).clickable { recent.forget(query) }.padding(17.dp).size(14.dp),
                    )
                }
            }
        }
    }
}
