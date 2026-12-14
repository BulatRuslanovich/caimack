// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.CaimackApi
import app.caimack.api.Playlist
import app.caimack.api.SearchResults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal fun String.searchable() = codePointCount(0, length) >= 2

/** Servers before playlist search returned no general matches for two characters. */
internal class CatalogSearch(private val api: CaimackApi) {
    private var legacyPlaylists: List<Playlist>? = null

    suspend fun find(query: String, limit: Int): SearchResults {
        val result = api.search(query, limit)
        if (result.playlists != null) return result
        return coroutineScope {
            val lists = async { playlists().filter { it.name.contains(query, ignoreCase = true) }.take(limit) }
            if (query.codePointCount(0, query.length) == 2 && result.isEmpty()) {
                val tracks = async { api.tracks(1, limit, query = query).items }
                val albums = async { api.albums(1, limit, query).items }
                val artists = async { api.artists(1, limit, query).items }
                val genres = async { api.genres().filter { it.name.contains(query, ignoreCase = true) }.take(limit) }
                SearchResults(
                    artists = artists.await(), albums = albums.await(), tracks = tracks.await(),
                    genres = genres.await(), playlists = lists.await(),
                )
            } else result.copy(playlists = lists.await())
        }
    }

    private suspend fun playlists(): List<Playlist> {
        legacyPlaylists?.let { return it }
        return try {
            (api.playlists() + api.publicPlaylists()).distinctBy { it.id }.also { legacyPlaylists = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing legacy endpoint should not hide music results.
            emptyList()
        }
    }
}

internal fun SearchResults.isEmpty() = top == null && tracks.isEmpty() && albums.isEmpty() &&
    artists.isEmpty() && genres.isEmpty() && playlists.isNullOrEmpty()

internal fun SearchResults.withoutTop(): SearchResults = if (top == null) this else copy(
    tracks = tracks.filterNot { it.id == top.track?.id },
    albums = albums.filterNot { it.id == top.album?.id },
    artists = artists.filterNot { it.id == top.artist?.id },
    genres = genres.filterNot { it.id == top.genre?.id },
)
