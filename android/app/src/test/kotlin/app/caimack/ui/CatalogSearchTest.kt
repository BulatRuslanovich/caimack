// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.*
import org.junit.Assert.*
import org.junit.Test

class CatalogSearchTest {
    @Test fun countsCharactersAndRemovesOnlyTheMatchingId() {
        assertFalse("🎵".searchable())
        assertTrue("Ян".searchable())
        val first = Track("1", "Song", "artist", "Artist", albumTitle = "First", durationSeconds = 66)
        val second = first.copy(id = "2", albumTitle = "Live")
        val results = SearchResults(tracks = listOf(first, second), top = SearchTopResult("Track", track = first))
        assertEquals(listOf(second), results.withoutTop().tracks)
        assertFalse(SearchResults(playlists = listOf(Playlist("p", "Playlist"))).isEmpty())
    }
}
