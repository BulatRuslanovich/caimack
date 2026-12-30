// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.SearchResults

internal fun String.searchable() = codePointCount(0, length) >= 2

internal fun SearchResults.isEmpty() = top == null && tracks.isEmpty() && albums.isEmpty() &&
    artists.isEmpty() && genres.isEmpty() && playlists.isEmpty()

internal fun SearchResults.withoutTop(): SearchResults = if (top == null) this else copy(
    tracks = tracks.filterNot { it.id == top.track?.id },
    albums = albums.filterNot { it.id == top.album?.id },
    artists = artists.filterNot { it.id == top.artist?.id },
    genres = genres.filterNot { it.id == top.genre?.id },
)
