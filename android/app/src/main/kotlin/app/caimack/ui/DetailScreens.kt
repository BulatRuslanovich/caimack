// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.navigation.NavController
import app.caimack.R
import app.caimack.api.Album
import app.caimack.api.Track
import app.caimack.sync.OfflineCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
internal fun AlbumScreen(id: String, nav: NavController, play: (List<Track>, Int) -> Unit, downloadedOnly: Boolean = false, account: @Composable () -> Unit) {
    val container = LocalContainer.current
    val api = catalogApi()
    val onBack: () -> Unit = { nav.popBackStack() }
    LoadCollection("album:$id", { api.album(id) }, onBack, account) { album ->
        val available = LocalAvailableTracks.current
        val tracks = remember(album.tracks, available, downloadedOnly) {
            if (downloadedOnly) album.tracks.filter { it.id in available } else album.tracks
        }
        CollectionPage(
            kind = stringResource(R.string.albums_kind),
            title = album.title,
            facts = listOfNotNull(album.artistName, album.year?.toString(), collectionTrackCount(tracks.size, album.tracks.size, downloadedOnly)),
            backdrop = container.media.cover(album.id, null, album.hasCover, small = true),
            onBack = onBack,
            account = account,
            cover = { Cover(container.media.cover(album.id, null, album.hasCover, small = false), album.title, it) },
            actions = { Actions(tracks, play, downloadedOnly = downloadedOnly, downloadTracks = album.tracks, libraryAction = { LibrarySaveButton("album", id) }, prominentPlay = true) },
        ) {
            if (downloadedOnly && tracks.isEmpty()) item { Empty(stringResource(R.string.downloads_empty_title)) }
            itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
                TrackRow(track, { play(tracks, index) }, downloadedOnly = downloadedOnly,
                    index = if (downloadedOnly) track.trackNumber ?: index + 1 else index + 1)
            }
            if (!downloadedOnly) item {
                Load("artist:${album.artistId}", { api.artist(album.artistId) }) { artist ->
                    val others = artist.albums.filter { it.id != album.id }
                    if (others.isNotEmpty()) {
                        AlbumShelf(stringResource(R.string.albums_more_by_artist, artist.name), others, nav)
                    }
                }
            }
        }
    }
}

@Composable
internal fun collectionTrackCount(count: Int, total: Int, downloadedOnly: Boolean): String =
    if (downloadedOnly) stringResource(R.string.downloads_count_of, count, total)
    else pluralStringResource(R.plurals.count_tracks, total, total)

@Composable
fun ArtistScreen(id: String, nav: NavController, play: (List<Track>, Int) -> Unit, downloadedOnly: Boolean = false) {
    val container = LocalContainer.current
    val api = catalogApi()
    val local = LocalOfflineLibrary.current
    Load(if (downloadedOnly) "artist-downloads:$id" else "artist:$id", {
        val artist = if (downloadedOnly) {
            artistForDownloads { page -> api.artist(id, page, if (local) OfflineCatalog.MAX_PAGE_SIZE else 200) }
        } else api.artist(id)
        if (!local && !container.libraryCache.offline.value) kotlinx.coroutines.withContext(Dispatchers.IO) {
            container.downloadedCatalog.remember(artist)
            if (artist.hasImage) container.scope.launch { container.downloadedCatalog.cacheArtwork(listOf("api/artists/${artist.id}/image"), container.http) }
        }
        artist
    }) { artist ->
        val albums = if (downloadedOnly) {
            val available = LocalAvailableCollections.current
            artist.albums.filter { ("album" to it.id) in available }
        } else artist.albums
        val available = LocalAvailableTracks.current
        val downloaded = remember(artist.tracks, available, downloadedOnly) {
            if (downloadedOnly) artist.tracks.items.filter { it.id in available } else emptyList()
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = playerContentPadding(bottom = 24.dp)) {
            item {
                DetailHeader(
                    kind = stringResource(R.string.artists_kind),
                    title = artist.name,
                    facts = listOfNotNull(
                        albums.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.count_albums, it, it) },
                        collectionTrackCount(downloaded.size, artist.tracks.total, downloadedOnly),
                    ),
                    round = true,
                    backdrop = container.media.artistImage(artist.id, artist.hasImage, small = true),
                ) { Cover(container.media.artistImage(artist.id, artist.hasImage, small = false), artist.name, it, round = true) }
            }
            if (downloadedOnly) {
                item {
                    Actions(downloaded, play, libraryAction = { LibrarySaveButton("artist", id) },
                        downloadedOnly = true, downloadTracks = emptyList())
                    SectionHeader(stringResource(R.string.nav_tracks))
                }
                itemsIndexed(downloaded, key = { _, track -> track.id }) { index, track ->
                    TrackRow(track, { play(downloaded, index) }, index = index + 1, downloadedOnly = true)
                }
            } else item {
                Load("artist-top:$id", { if (local) collectionTracks { api.artist(id, it, OfflineCatalog.MAX_PAGE_SIZE).tracks } else api.artistTopTracks(id) }) { top ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Actions(top, play, libraryAction = { LibrarySaveButton("artist", id) })
                        SectionHeader(stringResource(if (local) R.string.nav_tracks else R.string.artists_top_tracks))
                        top.take(5).forEachIndexed { index, track -> TrackRow(track, { play(top, index) }, index = index + 1) }
                    }
                }
            }
            if (albums.isNotEmpty()) {
                item { AlbumShelf(stringResource(R.string.artists_discography), albums, nav, downloadedOnly) }
            }
        }
    }
}

@Composable
fun GenreScreen(id: String, name: String, play: (List<Track>, Int) -> Unit) {
    val api = catalogApi()
    TrackPage("genre:$id", readableGenre(name), stringResource(R.string.tracks_empty), null, play) {
        api.genreTracks(id, it, TRACK_PAGE_SIZE)
    }
}

@Composable
fun MixScreen(kind: String, play: (List<Track>, Int) -> Unit) {
    if (!LocalOfflineLibrary.current && !recommendationsEnabled()) return
    val container = LocalContainer.current
    val api = catalogApi()
    val title = when (kind) {
        "new" -> R.string.home_new_arrivals
        "top" -> R.string.home_top_this_week
        else -> R.string.home_daily_mix
    }

    Load("mix:$kind", { api.homeMix(kind).tracks }) { tracks ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = playerContentPadding(bottom = 24.dp)) {
            item {
                DetailHeader(
                    kind = stringResource(R.string.mixes_kind),
                    title = stringResource(title),
                    facts = listOf(pluralStringResource(R.plurals.count_tracks, tracks.size, tracks.size)),
                ) { modifier ->
                    val lead = tracks.firstOrNull()
                    Cover(lead?.let { trackCover(it, small = false) }, lead?.albumTitle ?: stringResource(title), modifier)
                }
            }
            if (tracks.isEmpty()) {
                item { Empty(stringResource(R.string.mixes_empty)) }
            } else {
                item { Actions(tracks, play) }
                itemsIndexed(tracks) { index, track -> TrackRow(track, { play(tracks, index) }, index = if (kind == "top") index + 1 else null) }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun Actions(
    tracks: List<Track>,
    play: (List<Track>, Int) -> Unit,
    onMore: (() -> Unit)? = null,
    libraryAction: (@Composable () -> Unit)? = null,
    prominentPlay: Boolean = false,
    downloadedOnly: Boolean = false,
    downloadTracks: List<Track> = tracks,
    beforeDownload: suspend () -> Unit = {},
) {
    if (tracks.isEmpty() && downloadTracks.isEmpty()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            libraryAction?.invoke()
            onMore?.let { MoreButton(it) }
        }
        return
    }
    val palette = LocalPalette.current
    val container = LocalContainer.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val failed = stringResource(R.string.downloads_failed)
    val cancel = stringResource(R.string.downloads_cancel)
    val preparing by container.downloads.preparing.collectAsStateWithLifecycle()
    var confirmRemoval by remember(downloadTracks) { mutableStateOf(false) }
    val offline by container.downloads.state.collectAsStateWithLifecycle()
    val synchronization by container.syncStore.status.collectAsStateWithLifecycle()
    val librarySync = synchronization.enabled && container.syncStore.active
    val mine = if (librarySync) emptyList() else downloadTracks.mapNotNull { container.downloads.entry(it.id, offline) }
        .filter { it.pending || it.done }
    val pending = mine.any { it.pending } || downloadTracks.any { it.id in preparing }
    val complete = mine.count { it.done } == downloadTracks.size
    val enabled = tracks.isNotEmpty() && (!LocalOfflineLibrary.current || tracks.any { it.id in LocalAvailableTracks.current })

    if (confirmRemoval) ConfirmDownloadRemoval({ confirmRemoval = false }) {
        confirmRemoval = false
        if (complete) container.downloads.remove(downloadTracks.map { it.id })
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!prominentPlay) PlayActions(Modifier.weight(1f), enabled, tracks.map { it.id }, downloadedOnly) { play(tracks, 0) }
        libraryAction?.invoke()
        if (downloadTracks.isNotEmpty() && !librarySync && (pending || !LocalOfflineLibrary.current)) Box(
            Modifier.size(48.dp).clip(CircleShape).clickable {
                if (pending) {
                    container.downloads.cancelPending(downloadTracks.map { it.id })
                } else if (complete) confirmRemoval = true
                else container.scope.launch(Dispatchers.Main.immediate) {
                    val owner = container.accountKey
                    try {
                        container.downloads.add(
                            downloadTracks, container.settings.value, active = { container.accountKey == owner },
                            beforeDownload = beforeDownload,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        scope.launch { snackbar.showSnackbar(failed) }
                    }
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            when {
                pending -> CircularProgressIndicator(
                    progress = { mine.sumOf { if (it.done) 1.0 else it.percent / 100.0 }.toFloat() / downloadTracks.size },
                    modifier = Modifier.size(22.dp).semantics { contentDescription = cancel },
                    color = palette.primary,
                    trackColor = palette.raised,
                    strokeWidth = 2.5.dp,
                )
                complete -> Icon(Lucide.CircleArrowDown, stringResource(R.string.downloads_remove), tint = palette.primary)
                else -> Icon(Lucide.Download, stringResource(R.string.downloads_add), tint = palette.muted)
            }
        }
        if (prominentPlay) CollectionShuffleButton(enabled, compact = true)
        onMore?.let { MoreButton(it) }
        if (prominentPlay) {
            Spacer(Modifier.weight(1f))
            CollectionPlayButton(tracks.map { it.id }, enabled, size = 56.dp, iconSize = 24.dp, downloadedOnly = downloadedOnly) { play(tracks, 0) }
        }
    }
}

@Composable
private fun MoreButton(onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(Lucide.EllipsisVertical, stringResource(R.string.playlist_manage), tint = LocalPalette.current.muted)
    }
}

@Composable
private fun AlbumShelf(title: String, albums: List<Album>, nav: NavController, downloadedOnly: Boolean = false) {
    val media = LocalContainer.current.media
    Column(Modifier.padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionHeader(title)
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(albums, key = { it.id }) { album ->
                val cover = media.albumCover(album, small = true)
                Card(album.title, album.year?.toString() ?: album.artistName, { nav.navigate(AlbumRoute(album.id, downloadedOnly)) }, Modifier.width(116.dp), toneUrl = cover) {
                    Cover(cover, album.title, it)
                }
            }
        }
    }
}

@Composable
internal fun FavoriteDownloadAction(total: Int) {
    val container = LocalContainer.current
    val synchronization by container.syncStore.status.collectAsStateWithLifecycle()
    if (synchronization.enabled && container.syncStore.active) return
    val operation = container.favoriteDownloads
    val state by operation.state.collectAsStateWithLifecycle()
    val likes by container.favorites.state.collectAsStateWithLifecycle()
    val removed by container.downloads.removed.collectAsStateWithLifecycle()
    val revision by container.downloads.favoriteRevision.collectAsStateWithLifecycle()
    val current = state.takeIf { it.owner == container.accountKey }
    val pending = current?.running == true
    val done = current != null && !pending && current.total == total && total > 0 &&
        current.completed == total && current.removed == removed && current.likes == likes && current.revision == revision
    val palette = LocalPalette.current
    val offline by container.libraryCache.offline.collectAsStateWithLifecycle()
    val enabled = pending || (!done && !offline && !LocalOfflineLibrary.current)
    val cancel = stringResource(R.string.downloads_cancel)
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled) {
            if (pending) operation.cancel() else operation.start()
        },
        contentAlignment = Alignment.Center,
    ) {
        when {
            pending && state.collecting -> CircularProgressIndicator(
                modifier = Modifier.size(22.dp).semantics { contentDescription = cancel },
                color = palette.primary, strokeWidth = 2.5.dp,
            )
            pending -> CircularProgressIndicator(
                progress = { state.completed.toFloat() / state.total.coerceAtLeast(1) },
                modifier = Modifier.size(22.dp).semantics { contentDescription = cancel },
                color = palette.primary, trackColor = palette.raised, strokeWidth = 2.5.dp,
            )
            done -> Icon(Lucide.CircleArrowDown, stringResource(R.string.favorite_downloaded), tint = palette.primary)
            else -> Icon(Lucide.Download, stringResource(R.string.favorite_download_all),
                tint = palette.muted.copy(alpha = if (enabled) 1f else .45f))
        }
    }
}

@Composable
internal fun FavoriteDownloadMessage() {
    val container = LocalContainer.current
    val progress by container.favoriteDownloads.state.collectAsStateWithLifecycle()
    val sync by container.syncStore.status.collectAsStateWithLifecycle()
    if (progress.owner != container.accountKey || sync.enabled && container.syncStore.active) return
    val message = when {
        progress.collecting -> stringResource(R.string.favorite_collecting)
        progress.running -> stringResource(R.string.favorite_progress, progress.completed, progress.total)
        progress.listError -> stringResource(R.string.favorite_list_error)
        progress.errors > 0 -> stringResource(R.string.favorite_errors, progress.errors)
        else -> return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(message, style = Type.small, color = LocalPalette.current.muted, modifier = Modifier.weight(1f))
        if (!progress.running) androidx.compose.material3.TextButton(
            enabled = !LocalOfflineLibrary.current, onClick = container.favoriteDownloads::start,
        ) { Text(stringResource(R.string.favorite_retry)) }
    }
}
