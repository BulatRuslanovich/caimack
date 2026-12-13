// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import app.caimack.api.CatalogRead
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * No recommendation algorithm lives here: radio and mixes are server results. Filtering, sorting
 * and pagination only make the persisted catalog browsable.
 */
class OfflineCatalog(private val store: SyncStore, private val changed: () -> Unit) {
    val interceptor = Interceptor { chain ->
        val request = chain.request()
        val bound = store.boundAddress
        val path = request.url.encodedPath.substringAfter("/api/", "")
        // Lyrics have their own download cache and can gain word timing between snapshots.
        val lyrics = request.method == "GET" && path.startsWith("tracks/") && path.endsWith("/lyrics")
        if (
            !store.active ||
                bound == null ||
                !request.url.toString().startsWith(bound) ||
                request.header("X-Caimack-Sync") != null ||
                request.tag(CatalogRead::class.java) == CatalogRead.NetworkOnly ||
                path == "audiobooks" || path.startsWith("audiobooks/") || lyrics
        )
            return@Interceptor chain.proceed(request)
        val body =
            request.body
                ?.let { Buffer().also(it::writeTo).readUtf8() }
                ?.takeIf { it.startsWith("{") }
                ?.let { store.json.parseToJsonElement(it).jsonObject } ?: buildJsonObject {}
        val snapshot = store.snapshot ?: return@Interceptor chain.proceed(request)
        playlistRequest(request, path, body)?.let { return@Interceptor response(request, it) }
        val mutation = mutation(request.method, path, body, snapshot)
        if (mutation != null) {
            if (!store.enqueue(mutation)) throw IOException("Offline action could not be saved")
            changed()
            return@Interceptor response(
                request,
                mutationResult(mutation, store.catalogView() ?: throw IOException("Sync account changed")),
            )
        }
        fun local() = read(path, request.url, body, request.method, store::catalogView)
        if (path != "auth/me" && path != "config") {
            val local = local() ?: return@Interceptor chain.proceed(request)
            if (path.startsWith("home/mixes/")) store.offlineQueue = true
            return@Interceptor response(request, local)
        }
        try {
            chain.proceed(request)
        } catch (error: IOException) {
            local()?.let { response(request, it) } ?: throw error
        }
    }

    data class Result(val value: JsonElement = JsonNull, val code: Int = 200)

    private fun playlistRequest(request: Request, path: String, body: JsonObject): Result? = synchronized(store) {
        val parts = path.split('/')
        val id = parts.getOrNull(1)
        val method = request.method
        val membership = method == "PUT" && parts.size == 4 && parts.drop(2) == listOf("tracks", "membership")
        val copy = method == "POST" && parts.size == 3 && parts.last() == "copy-tracks"
        val create = method == "POST" && path == "playlists/with-tracks"
        val list = method == "GET" && path == "playlists/memberships"
        if (parts.first() != "playlists" || !(membership || copy || create || list)) return@synchronized null

        val data = store.catalogView() ?: throw IOException("Sync account changed")
        val owned = data.objects("playlists").filter { it.string("ownerId") == store.boundUser }
        if (list) {
            val track = request.url.queryParameter("trackId") ?: return@synchronized Result(code = 400)
            return@synchronized playlistMemberships(data, owned, track, store.pending())
        }

        fun queue(action: SyncAction) {
            if (!store.enqueue(action)) throw IOException("Offline action could not be saved")
            changed()
        }

        val wanted = (body["trackIds"] as? JsonArray).orEmpty().distinct()
        if (create) {
            val newId = body.string("requestId").ifEmpty { UUID.randomUUID().toString() }
            val prior = owned.find { it.string("id") == newId }
            fun result(playlist: JsonObject) = Result(playlist.with(
                "pendingSync" to JsonPrimitive(store.pending().any { it.kind == "playlistCreate" && it.entityId == newId }),
            ))
            if (prior != null) return@synchronized result(prior)
            if (store.edits().any { it.kind == "playlistCreate" && it.entityId == newId }) {
                return@synchronized Result(code = 404)
            }
            if (wanted.size > 10_000) return@synchronized Result(code = 400)
            if (!containsTracks(data, wanted)) return@synchronized Result(code = 404)
            queue(SyncAction(id = newId, kind = "playlistCreate", entityId = newId, payload = body))
            val created = store.catalogView()?.objects("playlists")?.find { it.string("id") == newId }
                ?: throw IOException("Sync account changed")
            return@synchronized result(created)
        }

        val destination = if (copy) body.string("destinationId") else id
        if (owned.none { it.string("id") == destination }) return@synchronized Result(code = 404)
        if (copy && data.objects("playlists").none { it.string("id") == id }) return@synchronized Result(code = 404)
        val tracks = if (copy) playlistTracks(data, id) else wanted
        if (tracks.size > 10_000 || (!copy && tracks.isEmpty())) return@synchronized Result(code = 400)
        val present = if (copy) true else {
            body["present"]?.jsonPrimitive?.booleanOrNull ?: return@synchronized Result(code = 400)
        }
        if (present && !containsTracks(data, tracks)) return@synchronized Result(code = 404)
        val current = playlistTracks(data, destination).toHashSet()
        val changedTracks = tracks.filter { (it in current) != present }
        val kind = if (present) "playlistAdd" else "playlistRemove"
        if (changedTracks.isNotEmpty()) {
            queue(SyncAction(kind = kind, entityId = destination, payload = buildJsonObject {
                put("trackIds", JsonArray(changedTracks))
            }))
        }
        val affected = tracks.toHashSet()
        val pending = store.pending().any { edit ->
            edit.entityId == destination && edit.kind in listOf("playlistAdd", "playlistRemove", "playlistCreate") &&
                (edit.payload["trackIds"] as? JsonArray).orEmpty().any { it in affected }
        }
        Result(buildJsonObject {
            put("changed", changedTracks.size)
            put("unchanged", tracks.size - changedTracks.size)
            put("pendingSync", pending)
        })
    }

    private fun mutation(
        method: String,
        path: String,
        body: JsonObject,
        snapshot: JsonObject,
    ): SyncAction? {
        if (method == "GET") return null
        val parts = path.split('/')
        fun action(kind: String, id: String? = null, payload: JsonObject = body) =
            SyncAction(kind = kind, entityId = id, payload = payload)
        preference(method, path) { body }?.let { return it }
        if (path == "me/library/organize" && method == "POST") {
            val mutation = action("libraryOrganize")
            try { organizeLibrary(view(snapshot, store.edits()), body, mutation.occurredAt) }
            catch (error: IllegalArgumentException) { throw IOException(error.message, error) }
            return mutation
        }
        if (parts.size == 4 && parts.take(2) == listOf("me", "library") && method in listOf("PUT", "DELETE")) {
            if (parts[2] !in listOf("album", "artist", "playlist")) throw IOException("Unknown library item")
            val data = view(snapshot, store.edits())
            if (method == "PUT" && data.objects(parts[2] + "s").none { it.string("id") == parts[3] })
                throw IOException("Library item is unavailable offline")
            return action("library", parts[3], buildJsonObject { put("kind", parts[2]); put("value", method == "PUT") })
        }
        if (parts.first() != "playlists") return null
        if (parts.size == 1 && method == "POST")
            return action("playlistCreate", UUID.randomUUID().toString())
        if (parts.size < 2) return null
        val id = parts[1]
        val current =
            view(snapshot, store.edits()).objects("playlists").find { it.string("id") == id }
                ?: throw IOException("Playlist is unavailable offline")
        if (current.string("ownerId") != store.boundUser && method != "GET")
            throw IOException("Only the playlist owner can edit it")
        if (parts.size == 2 && method == "DELETE") return action("playlistDelete", id)
        if (parts.size == 2 && method == "PUT") {
            val values =
                mapOf(
                    "name" to (body["name"] ?: JsonPrimitive("")),
                    "description" to (body["description"] ?: JsonNull),
                    "isPublic" to (body["isPublic"] ?: JsonPrimitive(false)),
                )
            val patch =
                JsonObject(values.filter { (key, value) -> (current[key] ?: JsonNull) != value })
            return action("playlistUpdate", id, patch)
        }
        if (parts.size == 3 && parts[2] == "tracks" && method == "POST")
            return action("playlistAdd", id)
        if (parts.size == 4 && parts[2] == "tracks") {
            if (parts[3] == "order" && method == "PUT") return action("playlistOrder", id)
            if (method == "DELETE")
                return action(
                    "playlistRemove",
                    id,
                    buildJsonObject { put("trackIds", JsonArray(listOf(JsonPrimitive(parts[3])))) },
                )
        }
        return null
    }

    private fun mutationResult(action: SyncAction, data: JsonObject): Result =
        when (action.kind) {
            "playlistCreate",
            "playlistUpdate" ->
                Result(data.objects("playlists").first { it.string("id") == action.entityId })
            else -> preferenceResult(action)
        }

    companion object {
        internal const val MAX_PAGE_SIZE = 10_000

        private fun playlistTracks(data: JsonObject, id: String?): List<JsonElement> =
            (data["playlistTracks"]?.jsonObject?.get(id) as? JsonArray).orEmpty()

        private fun containsTracks(data: JsonObject, wanted: List<JsonElement>): Boolean {
            val missing = wanted.toHashSet()
            return missing.isEmpty() || data.objects("tracks").any { track ->
                track["id"]?.let(missing::remove) == true && missing.isEmpty()
            }
        }

        internal fun playlistMemberships(
            data: JsonObject,
            owned: List<JsonObject>,
            trackId: String,
            pending: List<SyncAction>,
        ): Result {
            val track = JsonPrimitive(trackId)
            val changed = pending.asSequence()
                .filter { it.kind in listOf("playlistAdd", "playlistRemove", "playlistCreate") }
                .filter { track in (it.payload["trackIds"] as? JsonArray).orEmpty() }
                .mapTo(hashSetOf()) { it.entityId }
            return Result(JsonArray(owned.map { playlist ->
                val id = playlist.string("id")
                buildJsonObject {
                    put("playlist", playlist)
                    put("containsTrack", track in playlistTracks(data, id))
                    put("pendingSync", id in changed)
                }
            }))
        }

        internal fun response(request: Request, result: Result): Response =
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(result.code).message("Offline library")
                .body(result.value.toString().toResponseBody("application/json".toMediaType())).build()

        internal fun preference(method: String, path: String, body: () -> JsonObject): SyncAction? {
            if (method == "POST") {
                if (path == "history") return SyncAction(kind = "history", payload = body())
                if (path == "recommendations/rules") return SyncAction(kind = "tasteRule", payload = body())
            }
            if (method != "POST" && method != "DELETE") return null
            val parts = path.split('/')
            if (parts.size != 3 || parts.first() != "tracks" || parts.last() != "favorite") return null
            return SyncAction(kind = "favorite", entityId = parts[1], payload = buildJsonObject { put("value", method == "POST") })
        }

        internal fun preferenceResult(action: SyncAction): Result =
            if (action.kind == "tasteRule") Result(buildJsonObject {
                put("id", action.id)
                put("action", action.payload.string("action"))
                put("name", "")
            }) else Result(code = 204)

        fun view(snapshot: JsonObject, actions: List<SyncAction>): JsonObject {
            var tracks = snapshot.objects("tracks")
            var playlists = snapshot.objects("playlists")
            var savedLibrary = snapshot.objects("savedLibrary")
            var libraryFolders = snapshot.objects("libraryFolders")
            var libraryOrder = snapshot["libraryOrder"] ?: buildJsonObject {}
            fun save(kind: String, id: String?, at: String) {
                if (savedLibrary.none { it.string("kind") == kind && it.string("id") == id }) {
                    savedLibrary = savedLibrary + buildJsonObject { put("kind", kind); put("id", id); put("savedAt", at) }
                }
            }
            val membership = (snapshot["playlistTracks"] as? JsonObject).orEmpty().toMutableMap()
            val memberDates = (snapshot["playlistTrackAddedAt"] as? JsonObject).orEmpty().toMutableMap()
            var recent = (snapshot["recent"] as? JsonArray).orEmpty()
            for (action in actions) {
                val p = action.payload
                val id = action.entityId
                when (action.kind) {
                    "libraryOrganize" -> {
                        val current = buildJsonObject {
                            put("savedLibrary", JsonArray(savedLibrary)); put("libraryFolders", JsonArray(libraryFolders)); put("libraryOrder", libraryOrder)
                        }
                        // A concurrently removed destination must not break offline browsing.
                        val next = try { organizeLibrary(current, p, action.occurredAt) }
                            catch (_: IllegalArgumentException) { current }
                        savedLibrary = next.objects("savedLibrary")
                        libraryFolders = next.objects("libraryFolders")
                        libraryOrder = next["libraryOrder"] ?: buildJsonObject {}
                    }
                    "library" -> {
                        val kind = p.string("kind")
                        if (p["value"]?.jsonPrimitive?.booleanOrNull == true) save(kind, id, action.occurredAt)
                        else savedLibrary = savedLibrary.filterNot { it.string("kind") == kind && it.string("id") == id }
                    }
                    "favorite" -> tracks = tracks.map {
                            if (it.string("id") == id) it.with("isFavorite" to p.getValue("value"))
                            else it
                        }
                    "history" ->
                        recent =
                            listOf(p.getValue("trackId")) + recent.filter { it != p["trackId"] }
                    "playlistCreate" -> {
                        save("playlist", id, action.occurredAt)
                        if (playlists.any { it.string("id") == id }) continue
                        val initial = (p["trackIds"] as? JsonArray).orEmpty().distinct()
                        membership[id!!] = JsonArray(initial)
                        memberDates[id] = JsonObject(initial.associate { it.jsonPrimitive.content to JsonPrimitive(action.occurredAt) })
                        playlists =
                            playlists +
                                JsonObject(p - setOf("trackIds", "requestId")).with(
                                    "id" to JsonPrimitive(id),
                                    "ownerId" to
                                        snapshot.getValue("user").jsonObject.getValue("id"),
                                    "ownerName" to
                                        snapshot.getValue("user").jsonObject.getValue("username"),
                                    "trackCount" to JsonPrimitive(0),
                                    "durationSeconds" to JsonPrimitive(0),
                                )
                    }
                    "playlistUpdate" -> playlists = playlists.map {
                            if (it.string("id") == id) JsonObject(it + p) else it
                        }
                    "playlistDelete" -> {
                        playlists = playlists.filter { it.string("id") != id }
                        membership.remove(id)
                        memberDates.remove(id)
                    }
                    "playlistAdd",
                    "playlistRemove",
                    "playlistOrder" -> {
                        val old = (membership[id] as? JsonArray).orEmpty()
                        val wanted = (p["trackIds"] as? JsonArray).orEmpty()
                        val next =
                            when (action.kind) {
                                "playlistAdd" -> (old + wanted).distinct()
                                "playlistRemove" -> old.filter { it !in wanted }
                                else -> wanted.filter { it in old } + old.filter { it !in wanted }
                            }
                        membership[id!!] = JsonArray(next)
                        if (action.kind != "playlistOrder") {
                            val dates = (memberDates[id] as? JsonObject).orEmpty()
                            memberDates[id] = JsonObject(if (action.kind == "playlistAdd") {
                                dates + wanted.filterNot { it in old }.associate {
                                    it.jsonPrimitive.content to JsonPrimitive(action.occurredAt)
                                }
                            } else {
                                dates - wanted.map { it.jsonPrimitive.content }.toSet()
                            })
                        }
                    }
                }
            }
            val byId = tracks.associateBy { it.string("id") }
            val editedPlaylists = actions.filter { it.kind in setOf("playlistCreate", "playlistAdd", "playlistRemove", "playlistOrder") }.mapNotNull { it.entityId }.toSet()
            val coverFields = setOf("id", "title", "albumId", "albumTitle", "hasCover")
            playlists = playlists.map { playlist ->
                val id = playlist.string("id")
                // A saved shortcut may never have loaded its track membership.
                // Missing membership is not an empty playlist.
                if (membership[id] == null) return@map playlist
                val members =
                    (membership[id] as? JsonArray).orEmpty().mapNotNull {
                        byId[it.jsonPrimitive.content]
                    }
                val coverTracks = (playlist["coverTracks"] as? JsonArray)?.takeUnless { id in editedPlaylists }
                    ?: JsonArray(
                        members.asSequence().filter { it["hasCover"]?.jsonPrimitive?.booleanOrNull == true }
                            .distinctBy { it.string("albumId").ifEmpty { it.string("id") } }.take(4)
                            .map { track -> JsonObject(track.filterKeys { it in coverFields }) }
                            .toList(),
                    )
                playlist.with(
                    "trackCount" to JsonPrimitive(members.size),
                    "durationSeconds" to
                        JsonPrimitive(
                            members.sumOf { it["durationSeconds"]?.jsonPrimitive?.int ?: 0 }
                        ),
                    "coverTracks" to coverTracks,
                )
            }
            val sources = mutableMapOf<String, Map<String, JsonObject>>()
            savedLibrary = savedLibrary.mapNotNull { saved ->
                val kind = saved.string("kind")
                val byId = sources.getOrPut(kind) {
                    (if (kind == "playlist") playlists else snapshot.objects(kind + "s")).associateBy { it.string("id") }
                }
                val source = byId[saved.string("id")] ?: return@mapNotNull null
                // Downloaded subsets describe availability; saved summaries describe the full collection.
                // Pending playlist edits supply newly calculated totals instead.
                fun metadata(key: String): JsonElement {
                    val summary = saved[key]?.takeUnless { it is JsonNull }
                    val catalog = source[key]?.takeUnless { it is JsonNull }
                    return if (kind == "playlist" && saved.string("id") in editedPlaylists) catalog ?: summary ?: JsonNull
                    else summary ?: catalog ?: JsonNull
                }
                saved.with(
                    "title" to (source[if (kind == "album") "title" else "name"] ?: JsonPrimitive("")),
                    "subtitle" to (source[when (kind) { "album" -> "artistName"; "playlist" -> "ownerName"; else -> "" }] ?: JsonPrimitive("")),
                    "hasImage" to (source[if (kind == "artist") "hasImage" else "hasCover"] ?: JsonPrimitive(false)),
                    "coverTrackId" to (source["coverTrackId"] ?: JsonNull),
                    "coverTracks" to (source["coverTracks"] ?: saved["coverTracks"] ?: JsonNull),
                    "trackCount" to metadata("trackCount"),
                    "albumCount" to metadata("albumCount"),
                    "durationSeconds" to metadata("durationSeconds"),
                    "year" to metadata("year"),
                )
            }
            return snapshot.with(
                "savedLibrary" to JsonArray(savedLibrary),
                "libraryFolders" to JsonArray(libraryFolders),
                "libraryOrder" to libraryOrder,
                "tracks" to JsonArray(tracks),
                "playlists" to JsonArray(playlists),
                "playlistTracks" to JsonObject(membership),
                "playlistTrackAddedAt" to JsonObject(memberDates),
                "recent" to JsonArray(recent),
            )
        }

        fun read(
            path: String,
            url: HttpUrl,
            body: JsonObject,
            data: JsonObject,
            method: String = "GET",
        ): Result? = read(path, url, body, method) { data }

        private fun read(
            path: String,
            url: HttpUrl,
            body: JsonObject,
            method: String,
            catalog: () -> JsonObject?,
        ): Result? {
            if (method != "GET" && !(method == "POST" && path == "tracks/lookup")) return null
            val parts = path.split('/')
            val id = parts.getOrNull(1)
            val data by lazy { catalog() ?: throw IOException("Sync account changed") }
            val query = url.queryParameter("q").orEmpty().lowercase().trim()
            val tracks by lazy { data.objects("tracks") }
            fun matches(value: JsonObject) =
                query.isEmpty() ||
                    listOf("title", "name", "artistName", "albumTitle").any {
                        value.string(it).lowercase().contains(query)
                    }
            val ordered by lazy {
                tracks.filter(::matches).sortedWith(
                    compareBy<JsonObject> { it.string("title").lowercase() }.thenBy { it.string("id") }
                )
            }
            val albums by lazy { data.objects("albums").filter(::matches) }
            val artists by lazy { data.objects("artists").filter(::matches) }
            fun page(items: List<JsonElement>): Result {
                val size = (url.queryParameter("pageSize")?.toIntOrNull() ?: 50).coerceIn(1, MAX_PAGE_SIZE)
                val page = (url.queryParameter("page")?.toIntOrNull() ?: 1).coerceAtLeast(1)
                val start = ((page.toLong() - 1) * size).coerceAtMost(items.size.toLong()).toInt()
                return Result(
                    buildJsonObject {
                        put("items", JsonArray(items.subList(start, start + size.coerceAtMost(items.size - start))))
                        put("total", items.size)
                        put("page", page)
                        put("pageSize", size)
                    }
                )
            }
            fun albumTracks(id: String?) =
                tracks
                    .filter { it.string("albumId") == id }
                    .sortedWith(
                        compareBy<JsonObject> {
                                it["discNumber"]?.jsonPrimitive?.intOrNull ?: 0
                            }
                            .thenBy { it["trackNumber"]?.jsonPrimitive?.intOrNull ?: 0 }
                            .thenBy { it.string("title") }
                    )
            fun find(items: List<JsonObject>, id: String?) = items.firstOrNull {
                it.string("id") == id
            }
            fun result(value: JsonElement?) =
                if (value == null) Result(code = 404) else Result(value)
            val playlists by lazy { data.objects("playlists") }
            return when {
                path == "me/library" -> result(data["savedLibrary"] ?: JsonArray(emptyList()))
                path == "me/library/order" -> result(data["libraryOrder"] ?: buildJsonObject {})
                path == "me/library/folders" -> result(data["libraryFolders"] ?: JsonArray(emptyList()))
                path == "auth/me" -> result(data["user"])
                path == "config" ->
                    Result(
                        buildJsonObject {
                            put(
                                "recommendationsEnabled",
                                data["recommendationsEnabled"] ?: JsonPrimitive(false),
                            )
                        }
                    )
                path == "me/settings" -> result(data["settings"])
                path == "home/feed" -> result(data["feed"] ?: buildJsonObject { put("blocks", JsonArray(emptyList())) })
                path.startsWith("home/mixes/") -> {
                    val kind = parts.last().lowercase()
                    val key = mapOf("daily" to "dailyMix", "new" to "newArrivals", "top" to "topTracks")[kind]
                    val preview = (data["feed"] as? JsonObject)?.objects("blocks")?.find { it.string("baseKey") == key }
                    val full = (data["mixes"] as? JsonObject)?.get(kind)
                    result(full ?: preview?.let { buildJsonObject { put("tracks", it["tracks"] ?: JsonArray(emptyList())) } })
                }
                path == "tracks" || path == "search/tracks" -> {
                    val sort = url.queryParameter("sort").orEmpty().lowercase()
                    page(
                        when (sort) {
                            "recent",
                            "1" -> ordered.sortedByDescending { it.string("createdAt") }
                            "artist",
                            "2" -> ordered.sortedBy { it.string("artistName").lowercase() }
                            "album",
                            "3" -> ordered.sortedBy { it.string("albumTitle").lowercase() }
                            "bpm",
                            "4" ->
                                ordered.sortedBy {
                                    (it["cues"] as? JsonObject)
                                        ?.get("bpm")
                                        ?.jsonPrimitive
                                        ?.doubleOrNull ?: Double.MAX_VALUE
                                }
                            "key",
                            "5" ->
                                ordered.sortedWith(
                                    compareBy<JsonObject> {
                                            (it["key"] as? JsonObject)
                                                ?.string("camelot")
                                                ?.dropLast(1)
                                                ?.toIntOrNull() ?: Int.MAX_VALUE
                                        }
                                        .thenBy {
                                            (it["key"] as? JsonObject)
                                                ?.string("camelot")
                                                ?.lastOrNull()
                                        }
                                )
                            "loudness",
                            "6" ->
                                ordered.sortedByDescending {
                                    (it["loudness"] as? JsonObject)
                                        ?.get("lufs")
                                        ?.jsonPrimitive
                                        ?.doubleOrNull ?: -Double.MAX_VALUE
                                }
                            else -> ordered
                        }
                    )
                }
                path == "tracks/shuffle" -> Result(JsonArray(ordered.shuffled().take(200)))
                path == "tracks/lookup" -> {
                    val byId = tracks.associateBy { it.string("id") }
                    Result(
                        JsonArray(
                            (body["ids"] as? JsonArray).orEmpty().mapNotNull {
                                byId[it.jsonPrimitive.content]
                            }
                        )
                    )
                }
                parts.size == 3 && parts[0] == "tracks" && parts[2] == "lyrics" ->
                    data["lyrics"]?.jsonObject?.get(id)?.let { Result(it) } ?: Result(code = 204)
                parts.size == 3 && parts[0] == "tracks" && parts[2] == "waveform" -> {
                    val version = url.queryParameter("mediaVersion")
                    if (version != null && find(tracks, id)?.string("mediaVersion") != version)
                        Result(code = 404)
                    else result(data["waveforms"]?.jsonObject?.get(id))
                }
                path == "albums" || path == "search/albums" -> page(albums)
                parts.size == 2 && parts[0] == "albums" ->
                    result(
                        find(data.objects("albums"), id)
                            ?.with("tracks" to JsonArray(albumTracks(id)))
                    )
                path == "artists" || path == "search/artists" -> page(artists)
                parts.size >= 2 && parts[0] == "artists" -> {
                    val artistTracks = tracks.filter {
                        it.string("artistId") == id ||
                            it.objects("artists").any { a -> a.string("id") == id }
                    }
                    if (parts.last() == "top-tracks")
                        Result(
                            JsonArray(
                                artistTracks.take(
                                    url.queryParameter("limit")?.toIntOrNull()?.coerceIn(1, 50)
                                        ?: 10
                                )
                            )
                        )
                    else {
                        val albumIds = artistTracks.mapTo(hashSetOf()) { it.string("albumId") }
                        result(
                            find(data.objects("artists"), id)?.with(
                                "tracks" to page(artistTracks).value,
                                "albums" to JsonArray(data.objects("albums").filter { it.string("id") in albumIds }),
                            )
                        )
                    }
                }
                path == "genres" -> result(data["genres"])
                parts.size == 3 && parts[0] == "genres" && parts[2] == "tracks" -> {
                    val name = find(data.objects("genres"), id)?.string("name")
                    page(ordered.filter { it.string("genreName") == name })
                }
                path == "favorites" ->
                    page(ordered.filter { it["isFavorite"]?.jsonPrimitive?.booleanOrNull == true })
                path == "history/recent" -> {
                    val byId = tracks.associateBy { it.string("id") }
                    page(
                        (data["recent"] as? JsonArray).orEmpty().mapNotNull {
                            byId[it.jsonPrimitive.content]
                        }
                    )
                }
                path == "playlists" ->
                    Result(
                        JsonArray(
                            playlists.filter {
                                it.string("ownerId") == data["user"]?.jsonObject?.string("id")
                            }
                        )
                    )
                path == "playlists/public" ->
                    Result(
                        JsonArray(
                            playlists.filter {
                                it["isPublic"]?.jsonPrimitive?.booleanOrNull == true
                            }
                        )
                    )
                parts.size == 2 && parts[0] == "playlists" -> {
                    val byId = tracks.associateBy { it.string("id") }
                    val members =
                        (data["playlistTracks"]?.jsonObject?.get(id) as? JsonArray)
                            .orEmpty()
                            .mapNotNull { byId[it.jsonPrimitive.content] }
                    result(find(playlists, id)?.with(
                        "tracks" to JsonArray(members),
                        "trackAddedAt" to (data["playlistTrackAddedAt"]?.jsonObject?.get(id) ?: buildJsonObject {}),
                    ))
                }
                path == "search" ->
                    Result(
                        buildJsonObject {
                            val limit =
                                (url.queryParameter("limit")?.toIntOrNull() ?: 8).coerceIn(1, 100)
                            put("tracks", JsonArray(ordered.take(limit)))
                            put("albums", JsonArray(albums.take(limit)))
                            put("artists", JsonArray(artists.take(limit)))
                            put("playlists", JsonArray(playlists.filter { it.string("name").contains(query, ignoreCase = true) }
                                .sortedBy { !it.string("name").startsWith(query, ignoreCase = true) }.take(limit)))
                            put(
                                "genres",
                                JsonArray(data.objects("genres").filter(::matches).take(limit)),
                            )
                        }
                    )
                else -> null
            }
        }
    }
}
