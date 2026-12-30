// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.storage.replaceFile
import app.caimack.api.CatalogRead
import app.caimack.storage.sha256
import app.caimack.sync.OfflineCatalog
import app.caimack.sync.SyncAction
import app.caimack.sync.string
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import okhttp3.*

/** Account-bound metadata cache. Audio availability is checked separately. */
class LibraryCache(private val directory: File, private val identity: () -> String?,
    private val local: () -> JsonObject, private val json: Json,
    private val limits: LibraryCacheLimits = LibraryCacheLimits(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val edits: (String) -> List<SyncAction> = { emptyList() },
    private val confirmed: (String) -> List<SyncAction> = { emptyList() },
    private val observed: (String, Set<String>) -> Unit = { _, _ -> },
    private val favoriteIds: () -> Set<String>? = { null },
    private val localVersion: () -> Any? = { null },
    private val probeConnection: () -> Unit = {}) {
    val offline = MutableStateFlow(true)
    private var loadedFor: String? = null
    private data class Entry(val value: JsonElement, val bytes: Long)
    private val responses = linkedMapOf<String, Entry>()
    private var lastWrite = 0L
    private var lastAccountUse = 0L
    private data class CatalogView(val version: Any, val actions: List<SyncAction>, val data: JsonObject)
    private var catalog: CatalogView? = null
    private val retryAt = AtomicLong(clock() + limits.retryAfterMs)

    private fun folder(key: String) = File(directory, sha256(key))
    private fun file(key: String, path: String) = File(folder(key), sha256(path) + ".json")

    private fun load(key: String) {
        if (loadedFor != key) {
            responses.clear()
            catalog = null
            loadedFor = key
            val folder = folder(key)
            folder.mkdirs()
            lastWrite = 0L
            folder.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.lastModified() }?.forEach { file ->
                lastWrite = maxOf(lastWrite, file.lastModified())
                if (file.length() > limits.maxEntryBytes) { file.delete(); return@forEach }
                val entry = runCatching { json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
                val path = entry?.get("path")?.jsonPrimitive?.contentOrNull
                val value = entry?.get("value")
                if (path != null && value != null && file.name == sha256(path) + ".json")
                    responses[path] = Entry(value, file.length())
                else file.delete()
            }
            trim(key)
            touch(key)
            pruneAccounts(key)
        }
    }

    @Synchronized private fun catalog(key: String): JsonObject {
        load(key)
        val version = localVersion()
        val actions = edits(key)
        catalog?.let { if (it.version == version && it.actions == actions) return it.data }
        val data = merge(local(), responses.mapValues { it.value.value }, actions, favoriteIds())
        if (version != null) catalog = CatalogView(version, actions, data)
        return data
    }

    @Synchronized private fun remember(key: String, path: String, value: JsonElement, settings: Boolean) {
        load(key)
        if (settings && responses[path]?.value == value) return
        save(key, path, value)
        touch(key)
    }

    private fun touch(key: String) {
        lastAccountUse = maxOf(System.currentTimeMillis(), lastAccountUse + 1)
        folder(key).setLastModified(lastAccountUse)
    }

    private fun save(key: String, path: String, value: JsonElement) {
        val data = buildJsonObject { put("path", path); put("value", value) }.toString().toByteArray()
        if (data.size > limits.maxEntryBytes || data.size > limits.maxBytes) return
        folder(key).mkdirs()
        val target = file(key, path)
        replaceFile(target, durable = false) { it.write(data) }
        lastWrite = maxOf(System.currentTimeMillis(), lastWrite + 1)
        target.setLastModified(lastWrite)
        catalog = null
        responses.remove(path)
        responses[path] = Entry(value, data.size.toLong())
        trim(key)
    }

    private fun pruneAccounts(key: String) {
        val active = sha256(key)
        val accounts = directory.listFiles().orEmpty().filter {
            it.name.removeSuffix(".json").matches(Regex("[a-f0-9]{64}"))
        }.groupBy { it.name.removeSuffix(".json") }
        val others = accounts.filterKeys { it != active }.values.sortedByDescending { group -> group.maxOf { it.lastModified() } }
        var retained = 1
        others.forEach { group ->
            val bytes = group.sumOf { item ->
                if (item.isFile) item.length() else item.listFiles().orEmpty().sumOf { it.length() }
            }
            if (retained >= limits.maxAccounts || bytes > limits.maxBytes) group.forEach { it.deleteRecursively() }
            else retained++
        }
    }

    private fun trim(key: String) {
        var bytes = responses.values.sumOf { it.bytes }
        while (responses.size > limits.maxEntries || bytes > limits.maxBytes) {
            val oldest = responses.entries.first()
            bytes -= oldest.value.bytes
            file(key, oldest.key).delete()
            responses.remove(oldest.key)
        }
    }

    private val networkEpoch = AtomicLong()
    private val attempts = AtomicLong()
    private var published = 0L

    @Synchronized fun networkChanged() {
        networkEpoch.incrementAndGet()
        retryAt.set(0)
    }

    private fun disconnected() {
        retryAt.set(clock() + limits.retryAfterMs)
        offline.value = true
    }

    // Retrofit must choose the dispatcher before OkHttp can run the cache interceptor.
    fun isOfflineRead(request: Request): Boolean =
        offline.value && request.tag(CatalogRead::class.java) != CatalogRead.NetworkOnly && request.method == "GET" &&
            cacheable(request.url.encodedPath.substringAfter("/api/", ""))

    val interceptor = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath.substringAfter("/api/", "")
        val key = identity()
        val epoch = networkEpoch.get()
        val attempt = attempts.incrementAndGet()
        fun publish(available: Boolean) = synchronized(this@LibraryCache) {
            if (!chain.call().isCanceled() && epoch == networkEpoch.get() && key == identity() && attempt > published) {
                published = attempt
                if (available) offline.value = false else disconnected()
            }
        }
        val settings = path == "me/settings" && key != null
        val readable = request.method == "GET" && key != null && cacheable(path)
        val settingsRead = settings && request.method == "GET"
        fun cacheKey() = request.url.encodedPath + "?" + request.url.encodedQuery.orEmpty()
        fun fallback(): Response? {
            if (key == null || (!readable && !settingsRead) || identity() != key || request.tag(CatalogRead::class.java) == CatalogRead.NetworkOnly) return null
            val result = if (settings) synchronized(this@LibraryCache) {
                load(key)
                responses[cacheKey()]?.value?.let { OfflineCatalog.Result(it) }
            } else OfflineCatalog.read(path, request.url, buildJsonObject {}, catalog(key))
            if (result == null) return null
            if (identity() != key) return null
            return OfflineCatalog.response(request, result)
        }
        if (offline.value && readable) {
            fallback()?.let { cached ->
                val now = clock()
                val retry = retryAt.get()
                if (now >= retry && retryAt.compareAndSet(retry, now + limits.retryAfterMs)) probeConnection()
                return@Interceptor cached
            }
        }
        try {
            val sent = if (readable) confirmed(key) else emptyList()
            val response = chain.proceed(request)
            if (response.code >= 500 && (readable || settingsRead)) {
                if (readable) publish(false)
                fallback()?.let { response.close(); return@Interceptor it }
            }
            if (response.isSuccessful) {
                if (readable || settings) {
                    val value = runCatching { json.parseToJsonElement(response.peekBody(16L * 1024 * 1024).string()) }.getOrNull()
                    if (value != null && identity() == key) runCatching {
                        remember(key, cacheKey(), value, settings)
                        if (sent.isNotEmpty()) {
                            val trackIds = trackIds(value)
                            val firstHistoryPage = path == "history/recent" &&
                                (request.url.queryParameter("page")?.toIntOrNull() ?: 1) == 1
                            val seen = sent.filter { action ->
                                action.kind == "favorite" && action.entityId in trackIds ||
                                    action.kind == "history" && firstHistoryPage
                            }.mapTo(hashSetOf()) { it.id }
                            if (seen.isNotEmpty()) observed(key, seen)
                        }
                    }
                }
                if (path == "auth/me" || path == "auth/login" || readable) publish(true)
            }
            response
        } catch (error: IOException) {
            if (chain.call().isCanceled() || epoch != networkEpoch.get()) throw error
            if (readable || path == "auth/me") publish(false)
            fallback() ?: throw error
        }
    }

    companion object {
        private fun trackIds(value: JsonElement): Set<String> = buildSet {
            fun visit(node: JsonElement) {
                when (node) {
                    is JsonArray -> node.forEach(::visit)
                    is JsonObject -> {
                        if (node["isFavorite"] is JsonPrimitive) add(node.string("id"))
                        listOf("items", "tracks", "topTracks").forEach { node[it]?.let(::visit) }
                    }
                    else -> Unit
                }
            }
            visit(value)
        }

        fun cacheable(path: String): Boolean = path != "playlists/memberships" && (
            path in setOf("home/feed", "home/mixes/daily", "home/mixes/new", "home/mixes/top", "me/library", "me/library/folders", "me/library/order", "favorites", "history/recent", "genres") ||
                collectionPath.matches(path) || path.startsWith("search")
            )

        private val collectionPath = Regex("(tracks|albums|artists|playlists)(/[^/]+)?(/top-tracks)?|genres/[^/]+/tracks")

        fun merge(local: JsonObject, responses: Map<String, JsonElement>, edits: List<SyncAction> = emptyList(), favoriteIds: Set<String>? = null): JsonObject {
            fun rows(value: JsonElement?): List<JsonObject> = when (value) {
                is JsonArray -> value.mapNotNull { it as? JsonObject }
                is JsonObject -> rows(value["items"])
                else -> emptyList()
            }
            fun id(value: JsonObject) = value["id"]?.jsonPrimitive?.content.orEmpty()
            val tracks = linkedMapOf<String, JsonObject>()
            val albums = linkedMapOf<String, JsonObject>()
            val artists = linkedMapOf<String, JsonObject>()
            val artistOrders = (local["artistTrackOrder"] as? JsonObject).orEmpty().toMutableMap()
            val artistPages = mutableMapOf<String, MutableMap<Int, List<JsonPrimitive>>>()
            val playlists = linkedMapOf<String, JsonObject>()
            val membership = (local["playlistTracks"] as? JsonObject).orEmpty().toMutableMap()
            val memberDates = (local["playlistTrackAddedAt"] as? JsonObject).orEmpty().toMutableMap()
            var libraryOrder: JsonElement = local["libraryOrder"] ?: buildJsonObject {}
            var saved: JsonElement? = null
            var folders = local["libraryFolders"] ?: JsonArray(emptyList())
            var feed = local["feed"] ?: buildJsonObject { put("blocks", JsonArray(emptyList())) }
            val mixes = (local["mixes"] as? JsonObject).orEmpty().toMutableMap()
            var recent = local["recent"] ?: JsonArray(emptyList())
            fun add(target: MutableMap<String, JsonObject>, values: List<JsonObject>) { values.forEach { if (id(it).isNotEmpty()) target[id(it)] = it } }
            add(tracks, rows(local["tracks"])); add(albums, rows(local["albums"])); add(artists, rows(local["artists"])); add(playlists, rows(local["playlists"]))
            for ((url, value) in responses) {
                val path = url.substringBefore('?').removePrefix("/api/")
                val obj = value as? JsonObject
                when {
                    path == "home/feed" -> feed = value
                    path.startsWith("home/mixes/") -> mixes[path.substringAfterLast('/')] = value
                    path == "me/library/order" -> libraryOrder = value
                    path == "me/library" -> saved = value
                    path == "me/library/folders" -> folders = value
                    path == "tracks" || path == "search/tracks" || path == "favorites" || path == "history/recent" -> {
                        add(tracks, rows(value))
                        if (path == "history/recent") recent = JsonArray(rows(value).map { JsonPrimitive(id(it)) })
                    }
                    path == "albums" -> add(albums, rows(value))
                    path.startsWith("albums/") && obj != null -> { add(albums, listOf(obj)); add(tracks, rows(obj["tracks"])) }
                    path == "artists" -> add(artists, rows(value))
                    path.startsWith("artists/") && path.endsWith("/top-tracks") -> {
                        val artist = path.removePrefix("artists/").substringBefore('/')
                        val songs = rows(value)
                        add(tracks, songs)
                        artistPages.getOrPut(artist) { sortedMapOf() }[0] = songs.map { JsonPrimitive(id(it)) }
                    }
                    path.startsWith("artists/") && obj != null -> {
                        val songs = rows(obj["tracks"])
                        add(artists, listOf(obj)); add(albums, rows(obj["albums"])); add(tracks, songs)
                        val page = (obj["tracks"] as? JsonObject)?.string("page")?.toIntOrNull() ?: 1
                        val pages = artistPages.getOrPut(id(obj)) { sortedMapOf() }
                        // Responses are visited oldest first. A refreshed first page supersedes an older top.
                        if (page == 1) pages.remove(0)
                        pages[page] = songs.map { JsonPrimitive(id(it)) }
                    }
                    path == "playlists" || path == "playlists/public" -> add(playlists, rows(value))
                    path.startsWith("playlists/") && obj != null -> {
                        add(playlists, listOf(obj)); add(tracks, rows(obj["tracks"]))
                        membership[id(obj)] = JsonArray(rows(obj["tracks"]).map { JsonPrimitive(id(it)) })
                        memberDates[id(obj)] = obj["trackAddedAt"] ?: buildJsonObject {}
                    }
                    path == "search" && obj != null -> {
                        add(tracks, rows(obj["tracks"])); add(albums, rows(obj["albums"])); add(artists, rows(obj["artists"]))
                        add(playlists, rows(obj["playlists"]))
                    }
                }
            }
            // Track insertion order belongs to the downloads list. Preserve each artist's
            // ranking independently, including cached responses from previous app versions.
            for ((artist, pages) in artistPages) {
                val known = (artistOrders[artist] as? JsonArray).orEmpty()
                // Later pages can outlive page one in the bounded HTTP cache.
                val prefix = pages[0].orEmpty() + pages[1].orEmpty()
                val rest = pages.filterKeys { it > 1 }.values.flatten()
                artistOrders[artist] = JsonArray((prefix + known + rest).distinct())
            }
            // Library shortcuts carry enough metadata to remain visible even if their
            // detail page has never been visited. Do not discard unavailable collections.
            for (item in rows(saved)) {
                val itemId = id(item)
                val kind = item["kind"]?.jsonPrimitive?.content
                val title = item["title"] ?: JsonPrimitive("")
                val subtitle = item["subtitle"] ?: JsonPrimitive("")
                val image = item["hasImage"] ?: JsonPrimitive(false)
                when (kind) {
                    "album" -> albums.putIfAbsent(itemId, buildJsonObject {
                        put("id", itemId); put("title", title); put("artistId", ""); put("artistName", subtitle); put("hasCover", image)
                        listOf("trackCount", "durationSeconds", "year").forEach { key -> item[key]?.let { put(key, it) } }
                    })
                    "artist" -> artists.putIfAbsent(itemId, buildJsonObject {
                        put("id", itemId); put("name", title); put("hasImage", image)
                        listOf("trackCount", "albumCount").forEach { key -> item[key]?.let { put(key, it) } }
                    })
                    "playlist" -> playlists.putIfAbsent(itemId, buildJsonObject {
                        put("id", itemId); put("name", title); put("ownerName", subtitle); put("hasCover", image)
                        put("coverTrackId", item["coverTrackId"] ?: JsonNull)
                        item["coverTracks"]?.let { put("coverTracks", it) }
                        listOf("trackCount", "durationSeconds").forEach { key -> item[key]?.let { put(key, it) } }
                    })
                }
            }
            // The page cache is bounded. An automatic copy pinned by a full
            // favorites download can predate the like and its cached page.
            if (favoriteIds != null) tracks.replaceAll { id, track ->
                val liked = JsonPrimitive(id in favoriteIds)
                if (track["isFavorite"] == liked) track else JsonObject(track + ("isFavorite" to liked))
            }
            val mergedSaved = rows(saved ?: local["savedLibrary"]).distinctBy { it["kind"] to it["id"] }
            return OfflineCatalog.view(JsonObject(local + mapOf(
                "tracks" to JsonArray(tracks.values.toList()), "albums" to JsonArray(albums.values.toList()),
                "artists" to JsonArray(artists.values.toList()), "playlists" to JsonArray(playlists.values.toList()),
                "artistTrackOrder" to JsonObject(artistOrders),
                "playlistTracks" to JsonObject(membership), "savedLibrary" to JsonArray(mergedSaved),
                "playlistTrackAddedAt" to JsonObject(memberDates),
                "feed" to feed, "mixes" to JsonObject(mixes),
                "libraryFolders" to folders, "libraryOrder" to libraryOrder, "recent" to recent,
            )), edits)
        }
    }
}

data class LibraryCacheLimits(
    val maxEntries: Int = 128,
    val maxBytes: Long = 16L * 1024 * 1024,
    val maxEntryBytes: Long = 4L * 1024 * 1024,
    val maxAccounts: Int = 4,
    val retryAfterMs: Long = 5_000,
) {
    init {
        require(maxEntries > 0 && maxBytes > 0 && maxEntryBytes > 0 && retryAfterMs >= 0)
        require(maxAccounts > 0)
    }
}
