// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import app.caimack.api.TRACK_LOOKUP_LIMIT
import app.caimack.sync.OfflineCatalog.Result
import app.caimack.sync.OfflineCatalog.Companion.MAX_PAGE_SIZE
import java.io.IOException
import kotlinx.serialization.json.*
import okhttp3.HttpUrl

private val titleOrder = compareBy<JsonObject> { it.string("title").lowercase() }.thenBy { it.string("id") }

/** Immutable metadata for one account revision. Pages share indexes even when audio availability changes. */
internal class CatalogView(
    val data: JsonObject,
    val tracks: List<JsonObject> = data.objects("tracks"),
    val byId: Map<String, JsonObject> = tracks.associateBy { it.string("id") },
) {
    val ordered by lazy { tracks.sortedWith(titleOrder) }

    fun resolve(ids: List<JsonElement>?) = ids.orEmpty().mapNotNull { byId[it.jsonPrimitive.content] }
}

internal fun readCatalog(
    path: String,
    url: HttpUrl,
    body: JsonObject,
    method: String,
    catalog: () -> CatalogView?,
): Result? {
    if (method != "GET" && !(method == "POST" && path == "tracks/lookup")) return null
    val parts = path.split('/')
    val id = parts.getOrNull(1)
    val view by lazy { catalog() ?: throw IOException("Sync account changed") }
    val data by lazy { view.data }
    val query = url.queryParameter("q").orEmpty().lowercase().trim()
    val tracks by lazy { view.tracks }
    fun matches(value: JsonObject) =
        query.isEmpty() ||
            listOf("title", "name", "artistName", "albumTitle").any {
                value.string(it).lowercase().contains(query)
            }
    val ordered by lazy { if (query.isEmpty()) view.ordered else tracks.filter(::matches).sortedWith(titleOrder) }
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
            val ids = (body["ids"] as? JsonArray).orEmpty()
            if (ids.size > TRACK_LOOKUP_LIMIT) Result(code = 400)
            else Result(JsonArray(view.resolve(ids.distinct())))
        }
        parts.size == 3 && parts[0] == "tracks" && parts[2] == "lyrics" ->
            data["lyrics"]?.jsonObject?.get(id)?.let { Result(it) } ?: Result(code = 204)
        parts.size == 3 && parts[0] == "tracks" && parts[2] == "waveform" -> {
            val version = url.queryParameter("mediaVersion")
            if (version != null && view.byId[id]?.string("mediaVersion") != version)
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
            val credited = tracks.filter {
                it.string("artistId") == id ||
                    it.objects("artists").any { a -> a.string("id") == id }
            }
            val order = (data["artistTrackOrder"] as? JsonObject)?.get(id) as? JsonArray
            val artistTracks = if (order.isNullOrEmpty()) credited else {
                val remaining = credited.associateByTo(linkedMapOf()) { it.string("id") }
                order.mapNotNull { remaining.remove(it.jsonPrimitive.content) } + remaining.values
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
        path == "history/recent" -> page(view.resolve(data["recent"] as? JsonArray))
        path == "playlists" -> Result(JsonArray(playlists.filter {
            it.string("ownerId") == data["user"]?.jsonObject?.string("id")
        }))
        path == "playlists/public" -> Result(JsonArray(playlists.filter {
            it["isPublic"]?.jsonPrimitive?.booleanOrNull == true
        }))
        parts.size == 2 && parts[0] == "playlists" -> {
            val members = view.resolve(data["playlistTracks"]?.jsonObject?.get(id) as? JsonArray)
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
