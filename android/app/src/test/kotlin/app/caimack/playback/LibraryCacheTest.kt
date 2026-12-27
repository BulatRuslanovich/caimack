// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.api.*
import app.caimack.sync.OfflineCatalog
import java.nio.file.Files
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class LibraryCacheTest {
    @Test fun offlineRestartUsesOnlyTheCurrentAccountsConfirmedSettings() {
        val directory = Files.createTempDirectory("account-settings").toFile()
        var owner = "one"
        fun client(): OkHttpClient {
            val cache = LibraryCache(directory, { owner }, ::local, json)
            return OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
        }
        try {
            MockWebServer().use { web ->
                web.start()
                val request = Request.Builder().url(web.url("/api/me/settings")).build()
                val save = request.newBuilder().put("""{"quality":"Low"}""".toRequestBody()).build()
                val confirmed = """{"quality":"Low","timeZone":"UTC","disableAutoTransfer":false}"""
                web.enqueue(MockResponse.Builder().body(confirmed).build())
                client().newCall(save).execute().use { assertTrue(it.isSuccessful) }
                val restarted = client()
                repeat(3) { web.enqueue(MockResponse.Builder().code(503).build()) }
                restarted.newCall(save).execute().use { assertEquals(503, it.code) }
                restarted.newCall(request).execute().use { assertEquals(confirmed, it.body.string()) }
                owner = "two"
                restarted.newCall(request).execute().use { assertEquals(503, it.code) }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun `inactive account caches are bounded`() {
        val directory = Files.createTempDirectory("library-accounts").toFile()
        var owner = "alice"
        fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cache = LibraryCache(directory, { owner }, ::local, json, LibraryCacheLimits(maxAccounts = 2))
        cache.offline.value = false
        val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
        val web = MockWebServer()
        web.start()
        fun get(): AlbumDetail {
            web.enqueue(MockResponse.Builder().body(json.encodeToString(album)).build())
            return client.newCall(Request.Builder().url(web.url("/api/albums/album")).build())
                .execute().use { json.decodeFromString(it.body.string()) }
        }
        try {
            assertEquals(2, get().tracks.size)
            assertTrue(java.io.File(directory, hash("alice")).listFiles()!!.any { it.extension == "json" })
            owner = "bob"
            get()
            owner = "charlie"
            get()
            assertEquals(2, directory.listFiles()!!.count { it.isDirectory })
            assertFalse(java.io.File(directory, hash("alice")).exists())
            assertTrue(java.io.File(directory, hash("charlie")).exists())
        } finally { web.close(); directory.deleteRecursively() }
    }

    @Test fun `offline reads request a background probe without waiting for it`() {
        val directory = Files.createTempDirectory("library-recovery").toFile()
        MockWebServer().use { web ->
            web.start()
            var now = 0L
            var probes = 0
            val cache = LibraryCache(directory, { "account" }, ::local, json, clock = { now },
                probeConnection = { probes++ })
            cache.offline.value = false
            val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
            fun get() = client.newCall(Request.Builder().url(web.url("/api/albums/album")).build()).execute().use { it.body.string() }
            try {
                web.enqueue(MockResponse.Builder().body(json.encodeToString(album)).build())
                get()
                web.enqueue(MockResponse.Builder().code(503).build())
                get()
                assertTrue(cache.offline.value)
                get()
                assertEquals(2, web.requestCount)
                now = 5_000
                assertEquals(album.title, json.decodeFromString<AlbumDetail>(get()).title)
                get()
                assertEquals(2, web.requestCount)
                assertEquals(1, probes)
                assertTrue(cache.offline.value)
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun `offline catalog is reused until local tracks or account change`() {
        val directory = Files.createTempDirectory("library-catalog").toFile()
        var version = 0
        var builds = 0
        var account = "alice"
        val cache = LibraryCache(directory, { account }, {
            builds++
            DownloadedCatalog.snapshot(json, if (version == 0) listOf(downloaded) else listOf(downloaded, remote), emptyList())
        }, json, localVersion = { version })
        val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
        fun get(path: String) =
            client.newCall(Request.Builder().url("http://unused.invalid/api/$path").build()).execute().use { it.body.string() }
        try {
            assertEquals(1, json.decodeFromString<AlbumDetail>(get("albums/album")).tracks.size)
            get("artists/artist")
            get("tracks")
            assertEquals(1, builds)
            version++
            assertEquals(2, json.decodeFromString<AlbumDetail>(get("albums/album")).tracks.size)
            account = "bob"
            get("tracks")
            assertEquals(3, builds)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `network-only catalog reads cannot use an offline projection`() {
        val directory = Files.createTempDirectory("library-network-only").toFile()
        try {
            MockWebServer().use { web ->
                web.start()
                val cache = LibraryCache(directory, { "account" }, ::local, json)
                val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
                val read = Request.Builder().url(web.url("/api/albums/album")).build()
                val networkOnly = read.newBuilder().tag(CatalogRead::class.java, CatalogRead.NetworkOnly).build()
                assertTrue(cache.isOfflineRead(read))
                assertFalse(cache.isOfflineRead(networkOnly))
                client.newCall(read).execute().use { assertEquals(200, it.code) }
                assertEquals(0, web.requestCount)

                web.enqueue(MockResponse.Builder().code(503).build())
                client.newCall(networkOnly).execute().use { assertEquals(503, it.code) }
                assertEquals(1, web.requestCount)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun `responses are written separately and entry and byte budgets survive restart`() {
        val directory = Files.createTempDirectory("library-limits").toFile()
        MockWebServer().use { web ->
            web.start()
            val limits = LibraryCacheLimits(maxEntries = 2, maxBytes = 1_600, maxEntryBytes = 1_500)
            val cache = LibraryCache(directory, { "account" }, ::local, json, limits)
            cache.offline.value = false
            val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
            fun get(path: String) = client.newCall(Request.Builder().url(web.url("/api/$path")).build()).execute().close()
            fun files() = directory.walkTopDown().filter { it.isFile && it.extension == "json" }.toList()
            try {
                web.enqueue(MockResponse.Builder().body("{}").build())
                get("search?q=one")
                val first = files().single().apply { setLastModified(123L) }
                web.enqueue(MockResponse.Builder().body("{}").build())
                get("search?q=two")
                assertEquals(123L, first.lastModified())
                web.enqueue(MockResponse.Builder().body("{}").build())
                get("search?q=three")
                assertEquals(2, files().size)
                assertFalse(first.exists())
                repeat(3) { index ->
                    web.enqueue(MockResponse.Builder().body("""{"padding":"${"a".repeat(900)}"}""").build())
                    get("search?q=large-$index")
                }
                assertTrue(files().sumOf { it.length() } <= limits.maxBytes)
                val restored = LibraryCache(directory, { "account" }, ::local, json, limits)
                OkHttpClient.Builder().addInterceptor(restored.interceptor).build().newCall(
                    Request.Builder().url(web.url("/api/tracks")).build()).execute().close()
                assertTrue(files().sumOf { it.length() } <= limits.maxBytes)
                assertTrue(files().size <= limits.maxEntries)
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun `saved shortcut metadata survives offline without visiting details`() {
        val saved = Json.parseToJsonElement("""[{"kind":"playlist","id":"remote-mix","title":"Saved mix","subtitle":"Owner","hasImage":true,"trackCount":12,"durationSeconds":720,"savedAt":"2026-01-01T00:00:00Z"}]""")
        val data = LibraryCache.merge(local(), mapOf("/api/me/library?" to saved))
        val item = data.getValue("savedLibrary").jsonArray.single().jsonObject
        assertEquals("Saved mix", item["title"]?.jsonPrimitive?.content)
        assertEquals(12, item["trackCount"]?.jsonPrimitive?.int)
        assertEquals(720, item["durationSeconds"]?.jsonPrimitive?.int)
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val downloaded = Track("downloaded", "Downloaded", "artist", "Artist", albumId = "album", albumTitle = "Album", durationSeconds = 60)
    private val remote = downloaded.copy(id = "remote", title = "Unavailable")
    private fun local() = DownloadedCatalog.snapshot(json, listOf(downloaded), emptyList())
    private val album get() = AlbumDetail("album", "Album", "artist", "Artist", tracks = listOf(downloaded, remote))

    @Test fun `artist order survives loss of network and cold restart with alphabetical downloads`() {
        val directory = Files.createTempDirectory("artist-order").toFile()
        val web = MockWebServer()
        web.start()
        val base = web.url("/api/artists/artist").toString()
        val hit = downloaded.copy(id = "hit", title = "Zulu", artistId = "other", artists = listOf(ArtistRef("artist", "Artist")))
        val extra = downloaded.copy(id = "extra", title = "Alpha")
        val ranked = listOf(hit, remote, downloaded)
        val artist = ArtistDetail("artist", "Artist", albums = emptyList(), tracks = Paged(ranked, 3, 1, 50))
        fun cache() = LibraryCache(directory, { "account" }, {
            DownloadedCatalog.snapshot(json, listOf(extra, downloaded, hit), emptyList())
        }, json)
        fun client(cache: LibraryCache) = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
        fun get(http: OkHttpClient, suffix: String) = http.newCall(Request.Builder().url(base + suffix).build())
            .execute().use { it.body.string() }
        fun checkOrder(http: OkHttpClient) {
            fun page(n: Int) = json.decodeFromString<ArtistDetail>(get(http, "?page=$n&pageSize=2")).tracks.items.map { it.id }
            assertEquals(listOf("hit", "remote"), page(1))
            assertEquals(listOf("downloaded", "extra"), page(2))
            assertEquals(listOf("hit", "remote"), json.decodeFromString<List<Track>>(get(http, "/top-tracks?limit=2")).map { it.id })
        }
        try {
            val first = cache()
            first.offline.value = false
            val http = client(first)
            web.enqueue(MockResponse.Builder().body(json.encodeToString(artist)).build())
            get(http, "?page=1&pageSize=50")
            web.enqueue(MockResponse.Builder().body(json.encodeToString(ranked.take(2))).build())
            get(http, "/top-tracks?limit=2")
            web.close()
            checkOrder(http)
            assertTrue(first.offline.value)
            checkOrder(client(cache()))
        } finally { runCatching { web.close() }; directory.deleteRecursively() }
    }

    @Test fun `cached top alone reorders only the matching artist and preserves unranked downloads`() {
        val shared = listOf(downloaded, remote).map { it.copy(artists = listOf(ArtistRef("guest", "Guest"))) }
        val local = DownloadedCatalog.snapshot(json, shared, emptyList())
        val data = LibraryCache.merge(local, mapOf(
            "/api/artists/guest/top-tracks?limit=1" to json.encodeToJsonElement(shared.takeLast(1)),
        ))
        fun ids(id: String): List<String> {
            val result = OfflineCatalog.read("artists/$id", "http://test/api/artists/$id".toHttpUrl(), buildJsonObject {}, data)!!
            return json.decodeFromJsonElement<ArtistDetail>(result.value).tracks.items.map { it.id }
        }
        assertEquals(listOf("remote", "downloaded"), ids("guest"))
        assertEquals(listOf("downloaded", "remote"), ids("artist"))
    }

    @Test fun `partial downloads do not reduce saved collection totals`() {
        val saved = Json.parseToJsonElement("""[{"kind":"album","id":"album","title":"Album","trackCount":12,"durationSeconds":2400,"savedAt":"2026-01-01T00:00:00Z"}]""")
        val data = LibraryCache.merge(local(), mapOf("/api/me/library?" to saved))
        val item = data.getValue("savedLibrary").jsonArray.single().jsonObject
        assertEquals(12, item["trackCount"]?.jsonPrimitive?.int)
        assertEquals(2400, item["durationSeconds"]?.jsonPrimitive?.int)
        assertEquals(1, data.getValue("tracks").jsonArray.size)
    }

    @Test fun `offline album retains undownloaded tracks and saved folders`() {
        val data = LibraryCache.merge(local(), mapOf(
            "/api/albums/album?" to json.encodeToJsonElement(album),
            "/api/me/library?" to json.encodeToJsonElement(listOf(LibraryItem("album", "album", "Album", savedAt = "2026-01-01T00:00:00Z", folderId = "folder"))),
            "/api/me/library/folders?" to json.encodeToJsonElement(listOf(LibraryFolder("folder", "Music", createdAt = "2026-01-01T00:00:00Z"))),
        ))
        val result = OfflineCatalog.read("albums/album", "http://test/api/albums/album".toHttpUrl(), buildJsonObject {}, data)!!
        assertEquals(listOf("downloaded", "remote"), json.decodeFromJsonElement<AlbumDetail>(result.value).tracks.map { it.id })
        val library = json.decodeFromJsonElement<List<LibraryItem>>(data.getValue("savedLibrary"))
        assertEquals("folder", library.first { it.kind == "album" }.folderId)
        assertEquals(1, data.getValue("libraryFolders").jsonArray.size)
    }

    @Test fun `saved collections without downloaded audio remain in the main library`() {
        val item = LibraryItem("album", "remote-album", "Not downloaded", savedAt = "2026-01-01T00:00:00Z")
        val data = LibraryCache.merge(local(), mapOf("/api/me/library?" to json.encodeToJsonElement(listOf(item))))
        val items = json.decodeFromJsonElement<List<LibraryItem>>(data.getValue("savedLibrary"))
        assertTrue(items.any { it.id == "remote-album" && it.title == "Not downloaded" })
        assertFalse(items.any { it.id == "album" })
    }

    @Test fun `an explicitly empty library never acquires downloaded collections`() {
        val data = LibraryCache.merge(local(), mapOf("/api/me/library?" to JsonArray(emptyList())))
        assertTrue(data.getValue("savedLibrary").jsonArray.isEmpty())
        assertEquals(1, data.getValue("tracks").jsonArray.size)
    }

    @Test fun `downloaded albums and artists are not appended to saved membership`() {
        val saved = LibraryItem("artist", "saved-artist", "Saved artist", savedAt = "2026-01-01T00:00:00Z")
        val data = LibraryCache.merge(local(), mapOf("/api/me/library?" to json.encodeToJsonElement(listOf(saved))))
        val items = json.decodeFromJsonElement<List<LibraryItem>>(data.getValue("savedLibrary"))
        assertEquals(listOf("saved-artist"), items.map { it.id })
    }

    @Test fun `server metadata survives cold restart and is isolated between accounts`() {
        val directory = Files.createTempDirectory("library-cache").toFile()
        val web = MockWebServer()
        web.start()
        var account = "server|user-one"
        val base = web.url("/").toString()
        fun cache() = LibraryCache(directory, { account }, ::local, json)
        fun client(cache: LibraryCache) = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
        fun get(client: OkHttpClient, path: String) = client.newCall(Request.Builder().url(base + "api/" + path).build()).execute().use { it.body.string() }
        try {
            val first = cache()
            val http = client(first)
            web.enqueue(MockResponse.Builder().body("{}").build())
            get(http, "auth/me")
            assertFalse(first.offline.value)
            web.enqueue(MockResponse.Builder().body(json.encodeToString(album)).build())
            get(http, "albums/album")
            web.close()
            val failedOver = json.decodeFromString<AlbumDetail>(get(http, "albums/album"))
            assertTrue(first.offline.value)
            assertEquals(2, failedOver.tracks.size)
            val restored = cache()
            assertEquals(2, json.decodeFromString<AlbumDetail>(get(client(restored), "albums/album")).tracks.size)
            account = "server|user-two"
            assertEquals(1, json.decodeFromString<AlbumDetail>(get(client(restored), "albums/album")).tracks.size)
        } finally { runCatching { web.close() }; directory.deleteRecursively() }
    }

    @Test fun `network authentication success restores online requests`() {
        val directory = Files.createTempDirectory("library-cache").toFile()
        MockWebServer().use { web ->
            web.start()
            try {
                val cache = LibraryCache(directory, { "account" }, ::local, json)
                val client = OkHttpClient.Builder().addInterceptor(cache.interceptor).build()
                fun get(path: String) = client.newCall(Request.Builder().url(web.url("/api/$path")).build()).execute().use { it.body.string() }
                get("albums/album")
                assertEquals(0, web.requestCount)
                web.enqueue(MockResponse.Builder().body("{}").build())
                get("auth/me")
                web.enqueue(MockResponse.Builder().body(json.encodeToString(album)).build())
                assertEquals(2, json.decodeFromString<AlbumDetail>(get("albums/album")).tracks.size)
                assertFalse(cache.offline.value)
                assertEquals(2, web.requestCount)
            } finally { directory.deleteRecursively() }
        }
    }
}
