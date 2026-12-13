// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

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

    @Test fun twoLettersAlsoWorkAgainstAnOlderServer() = runBlocking {
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when (request.url.encodedPath) {
                        "/api/search" -> """{"albums":[],"tracks":[],"artists":[],"genres":[]}"""
                        "/api/playlists", "/api/playlists/public" -> """[{"id":"p","name":"North"},{"id":"x","name":"Other"}]"""
                        "/api/tracks" -> """{"items":[{"id":"1","title":"Nocturne","artistId":"a","artistName":"Artist","durationSeconds":50}],"total":1,"page":1,"pageSize":25}"""
                        "/api/albums", "/api/artists" -> """{"items":[],"total":0,"page":1,"pageSize":25}"""
                        "/api/genres" -> "[]"
                        else -> return MockResponse.Builder().code(404).build()
                    }
                    return MockResponse.Builder().body(body).build()
                }
            }
            web.start()
            val api = Retrofit.Builder().baseUrl(web.url("/"))
                .addConverterFactory(Json.asConverterFactory("application/json".toMediaType()))
                .build().create(CaimackApi::class.java)
            val found = CatalogSearch(api).find("No", 25)
            assertEquals("Nocturne", found.tracks.single().title)
            assertEquals("North", found.playlists.orEmpty().single().name)
        }
    }
}
