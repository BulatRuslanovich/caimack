// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.api.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalLibraryTest {
    @Test fun `counts unique downloads and artist credits and prefers current synced membership`() {
        val first = Track("a", "One", "artist", "Artist", artists = listOf(ArtistRef("artist", "Artist"), ArtistRef("guest", "Guest")),
            albumId = "album", durationSeconds = 60)
        val second = first.copy(id = "b", artists = null)
        val playlists = listOf(PlaylistDetail("p", "Playlist", tracks = listOf(first, second)))
        val synced = Json.parseToJsonElement("""{"p":["a","missing"]}""").jsonObject
        val counts = collectionAvailability(listOf(first, first, second), playlists, synced)
        assertEquals(2, counts["album" to "album"])
        assertEquals(2, counts["artist" to "artist"])
        assertEquals(1, counts["artist" to "guest"])
        assertEquals(1, counts["playlist" to "p"])
    }

    @Test fun `availability includes guests and partial playlists but excludes unavailable collections`() {
        val song = Track("one", "One", "artist", "Artist", artists = listOf(ArtistRef("guest", "Guest")),
            albumId = "album", durationSeconds = 60)
        val missing = song.copy(id = "missing", albumId = "remote")
        val playlists = listOf(PlaylistDetail("partial", "Partial", tracks = listOf(missing, song)),
            PlaylistDetail("unavailable", "Unavailable", tracks = listOf(missing)))
        val synced = Json.parseToJsonElement("""{"synced":["one"],"absent":["missing"]}""").jsonObject
        assertEquals(setOf("album" to "album", "artist" to "artist", "artist" to "guest",
            "playlist" to "partial", "playlist" to "synced"), collectionAvailability(listOf(song), playlists, synced).keys)
        assertEquals(emptyMap<Pair<String, String>, Int>(), collectionAvailability(emptyList(), playlists, synced))
    }
}
