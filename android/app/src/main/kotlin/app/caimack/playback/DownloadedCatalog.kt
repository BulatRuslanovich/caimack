// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.storage.replaceFile
import app.caimack.storage.sha256
import java.io.File
import app.caimack.api.*
import app.caimack.sync.OfflineCatalog
import kotlinx.serialization.json.*
import okhttp3.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A read-only projection of completed downloads, independent of the server. */
class DownloadedCatalog(private val directory: File, private val json: Json, private val address: () -> String?,
    private val tracks: () -> List<Track>, private val synchronized: () -> JsonObject?,
    private val identity: () -> String?, legacyArtworkDirectory: File? = null) {
    private val artwork = DownloadedArtwork(File(directory, "artwork"), legacyArtworkDirectory)
    val revision = artwork.revision
    val catalogRevision = MutableStateFlow(0L)
    private var metadataFor: String? = null
    private var cachedMetadata: JsonObject = buildJsonObject {}

    internal fun artworkIndex(available: List<Track>, extraPaths: List<String> = emptyList()): Map<String, String> {
        val account = identity() ?: return emptyMap()
        val server = address() ?: return emptyMap()
        val paths = DownloadedArtwork.paths(available) + playlists(account).map { "api/playlists/${it.id}/cover" } + extraPaths
        return buildMap {
            paths.distinct().forEach { path -> artwork.asset(server, path, account)?.let { put(path, it) } }
        }
    }

    fun asset(path: String): String? {
        val server = address() ?: return null
        val account = identity() ?: return null
        artwork.asset(server, path, account)?.let { return it }
        if (path.startsWith("api/tracks/") && path.endsWith("/cover")) {
            val id = path.split('/').getOrNull(2)
            val album = tracks().firstOrNull { it.id == id }?.albumId ?: return null
            return artwork.asset(server, "api/albums/$album/cover", account)
        }
        return null
    }

    fun cachedUrl(url: String): String? {
        val server = address() ?: return null
        if (!url.startsWith(server)) return null
        return asset(url.removePrefix(server).substringBefore('?'))
    }

    fun cacheArtwork(paths: List<String>, http: OkHttpClient) {
        val server = address() ?: return
        val account = identity() ?: return
        artwork.cache(server, paths, http, account)
    }

    fun invalidateArtwork(path: String) {
        val server = address() ?: return
        val account = identity() ?: return
        artwork.invalidate(server, path, account)
    }

    fun cacheTrackArtwork(tracks: List<Track>, http: OkHttpClient) = cacheArtwork(DownloadedArtwork.paths(tracks), http)

    private fun metadataFile(key: String) = File(directory, "metadata-" + sha256(key) + ".json")

    @Synchronized private fun metadata(key: String): JsonObject {
        if (metadataFor != key) {
            cachedMetadata = runCatching { json.parseToJsonElement(metadataFile(key).readText()).jsonObject }
                .getOrDefault(buildJsonObject {})
            metadataFor = key
        }
        return cachedMetadata
    }

    private fun write(key: String, data: JsonObject) {
        directory.mkdirs()
        replaceFile(metadataFile(key)) { it.write(data.toString().encodeToByteArray()) }
        metadataFor = key
        cachedMetadata = data
        catalogRevision.update { it + 1 }
    }

    @Synchronized
    fun remember(playlist: PlaylistDetail, account: String? = identity()) {
        val key = account?.takeIf { it == identity() } ?: return
        val data = metadata(key)
        val all = playlists(key).filterNot { it.id == playlist.id } + playlist
        write(key, JsonObject(data + ("playlists" to json.encodeToJsonElement(all))))
    }

    internal fun playlist(id: String) = playlists().firstOrNull { it.id == id }

    internal fun yearRecap(): YearRecap? = identity()?.let { metadata(it)["yearRecap"] }
        ?.let { runCatching { json.decodeFromJsonElement<YearRecap>(it) }.getOrNull() }

    @Synchronized
    internal fun remember(recap: YearRecap, account: String) {
        if (account != identity()) return
        val data = metadata(account)
        val value = json.encodeToJsonElement(recap)
        if (data["yearRecap"] != value) write(account, JsonObject(data + ("yearRecap" to value)))
    }

    @Synchronized
    fun remember(artist: ArtistDetail) {
        val key = identity() ?: return
        val data = metadata(key)
        val all = artists(key).filterNot { it.id == artist.id } + Artist(artist.id, artist.name, hasImage = artist.hasImage)
        val orders = (data["artistTrackOrder"] as? JsonObject).orEmpty().toMutableMap()
        if (artist.tracks.page == 1) {
            val ids = artist.tracks.items.map { JsonPrimitive(it.id) }
            val tail = if (ids.size < artist.tracks.total) (orders[artist.id] as? JsonArray).orEmpty() else emptyList()
            orders[artist.id] = JsonArray((ids + tail).distinct().take(artist.tracks.total))
        }
        write(key, JsonObject(data + mapOf(
            "artists" to json.encodeToJsonElement(all),
            "artistTrackOrder" to JsonObject(orders),
        )))
    }

    private fun artists(key: String? = identity()): List<Artist> = key?.let { metadata(it)["artists"] }
        ?.let { runCatching { json.decodeFromJsonElement<List<Artist>>(it) }.getOrNull() }.orEmpty()

    private fun playlists(key: String? = identity()): List<PlaylistDetail> = key?.let { metadata(it)["playlists"] }
        ?.let { runCatching { json.decodeFromJsonElement<List<PlaylistDetail>>(it) }.getOrNull() }.orEmpty()

    fun availableCollections(available: List<Track>): Map<Pair<String, String>, Int> =
        collectionAvailability(available, playlists(), synchronized()?.get("playlistTracks") as? JsonObject)

    fun localSnapshot(): JsonObject {
        val account = identity()
        val playlists = playlists(account)
        // Retain known playlist members even when their audio is not downloaded.
        val songs = (tracks() + playlists.flatMap { it.tracks }).distinctBy { it.id }
        val portraits = songs.flatMap { it.artists.orEmpty() + ArtistRef(it.artistId, it.artistName) }
            .distinctBy { it.id }.map { Artist(it.id, it.name, hasImage = asset("api/artists/${it.id}/image") != null) }
        val synced = synchronized()
        val data = snapshot(json, songs, playlists, synced, artists(account) + portraits)
        // Downloading is not a library-save operation. Membership comes only from
        // the account's saved library (or the cached server response).
        return JsonObject(data + mapOf(
            "artistTrackOrder" to (account?.let { metadata(it)["artistTrackOrder"] } ?: buildJsonObject {}),
            "libraryOrder" to (synced?.get("libraryOrder") ?: buildJsonObject {}),
            "savedLibrary" to (synced?.get("savedLibrary") ?: JsonArray(emptyList())),
            "libraryFolders" to (synced?.get("libraryFolders") ?: JsonArray(emptyList())),
        ))
    }

    companion object {
        fun snapshot(json: Json, tracks: List<Track>, playlists: List<PlaylistDetail>, synced: JsonObject? = null, knownArtists: List<Artist> = emptyList()): JsonObject {
            val unique = tracks.distinctBy { it.id }
            val ids = unique.map { it.id }.toSet()
            val albums = unique.filter { it.albumId != null }.groupBy { it.albumId!! }.map { (id, songs) ->
                val lead = songs.first()
                Album(id, lead.albumTitle.orEmpty(), lead.artistId, lead.artistName, lead.year,
                    songs.size, songs.sumOf { it.durationSeconds }, songs.any { it.hasCover })
            }
            val artistCredits = unique.flatMap { song -> (song.artists.orEmpty() + ArtistRef(song.artistId, song.artistName)).distinctBy { it.id } }
            val artistCounts = artistCredits.groupingBy { it.id }.eachCount()
            val illustratedArtists = knownArtists.filter { it.hasImage }.mapTo(hashSetOf()) { it.id }
            val artists = artistCredits.distinctBy { it.id }.map { artist ->
                Artist(artist.id, artist.name, artistCounts.getValue(artist.id), artist.id in illustratedArtists)
            }
            val savedPlaylists = playlists.map { it.copy(tracks = it.tracks.filter { song -> song.id in ids }, coverTrackId = it.coverTrackId?.takeIf { id -> id in ids } ?: it.tracks.firstOrNull { song -> song.id in ids }?.id) }.filter { it.tracks.isNotEmpty() }
            val syncedPlaylists = (synced?.get("playlists") as? JsonArray).orEmpty().map { it.jsonObject }
            val membership = buildJsonObject {
                savedPlaylists.forEach { put(it.id, json.encodeToJsonElement(it.tracks.map(Track::id))) }
                (synced?.get("playlistTracks") as? JsonObject).orEmpty().forEach { (id, members) ->
                    put(id, JsonArray(members.jsonArray.filter { it.jsonPrimitive.content in ids }))
                }
            }
            val memberDates = buildJsonObject {
                savedPlaylists.forEach { put(it.id, json.encodeToJsonElement(it.trackAddedAt.filterKeys { id -> id in ids })) }
                (synced?.get("playlistTrackAddedAt") as? JsonObject).orEmpty().forEach { (id, dates) -> put(id, dates) }
            }
            val lists = (savedPlaylists.map { json.encodeToJsonElement(it).jsonObject } + syncedPlaylists)
                .distinctBy { it["id"] }.filter { membership[it["id"]?.jsonPrimitive?.content]?.jsonArray?.isNotEmpty() == true }
            val saved = buildJsonArray {
                fun entry(kind: String, id: String) { add(buildJsonObject {
                    put("kind", kind); put("id", id); put("savedAt", "1970-01-01T00:00:00Z")
                }) }
                albums.forEach { entry("album", it.id) }
                artists.forEach { entry("artist", it.id) }
                lists.forEach { entry("playlist", it.getValue("id").jsonPrimitive.content) }
            }
            return OfflineCatalog.view(buildJsonObject {
                put("tracks", json.encodeToJsonElement(unique)); put("albums", json.encodeToJsonElement(albums))
                put("artists", json.encodeToJsonElement(artists)); put("playlists", JsonArray(lists))
                put("playlistTracks", membership); put("savedLibrary", saved); put("libraryFolders", JsonArray(emptyList()))
                put("playlistTrackAddedAt", memberDates)
                put("genres", json.encodeToJsonElement(unique.filter { !it.genreName.isNullOrBlank() }.groupBy { it.genreName!! }.map { (name, songs) ->
                    Genre(name, name, songs.size, songs.mapNotNull { it.albumId }.distinct().take(4))
                }))
            }, emptyList())
        }
    }
}
