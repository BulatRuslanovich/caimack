// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.json.*

internal class ExportInput(input: InputStream, private val limit: Long = 1L shl 30) : FilterInputStream(input) {
    var count = 0L
        private set

    private fun record(length: Int) {
        if (length > 0) count += length
        if (count > limit) throw IOException("Offline export is too large")
    }

    override fun read(): Int = super.read().also { if (it >= 0) record(1) }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
        super.read(bytes, offset, length).also(::record)
}

internal class BindingMismatch : IOException("Different sync account or server")

internal fun JsonObject.requiredText(field: String): String =
    (get(field) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        ?: throw IllegalArgumentException("Invalid sync field $field")

internal data class SyncVersions(
    val server: String,
    val catalog: String?,
    val state: String?,
) {
    val legacy get() = catalog == null
}

internal fun JsonObject.versions(user: String, server: String?, legacy: Boolean = false): SyncVersions {
    val identity = requiredText("serverId")
    if (server != null && identity != server || requiredText("userId") != user) throw BindingMismatch()
    if (legacy) return SyncVersions(identity, null, null)
    require(get("statusVersion") == JsonPrimitive(1))
    return SyncVersions(identity, requiredText("catalogRevision"), requiredText("stateRevision"))
}

private val personalFields = setOf(
    "user", "settings", "recent", "savedLibrary", "libraryFolders", "libraryOrder", "playlists",
    "playlistTracks", "playlistTrackAddedAt", "recommendationsEnabled", "mixes", "radio", "feed",
)

private val identifier = Regex("[a-zA-Z0-9_-]+")
private val hash = Regex("[0-9a-f]{64}")
private val assetPath = Regex("api/(albums|artists|playlists)/([a-zA-Z0-9_-]+)/(cover|image)")

private fun JsonObject.entities(field: String): Set<String> {
    val array = getValue(field).jsonArray
    return array.mapTo(hashSetOf()) { it.jsonObject.requiredText("id") }.also { ids ->
        require(ids.size == array.size && ids.all(identifier::matches))
    }
}

internal fun JsonObject.validateAssets() {
    val paths = hashSetOf<String>()
    get("assets")?.jsonArray?.forEach {
        val asset = it.jsonObject
        val path = asset.requiredText("path")
        require(paths.add(path) && assetPath.matches(path) && identifier.matches(asset.requiredText("version")))
    }
}

internal fun JsonObject.validateVersioned(user: String, server: String) {
    require(get("protocol") == JsonPrimitive(1))
    if (getValue("user").jsonObject.requiredText("id") != user || requiredText("serverId") != server)
        throw BindingMismatch()
    requiredText("catalogRevision")
    requiredText("stateRevision")
    requiredText("generatedAt")
    requiredText("vectorVersion")
    val tracks = entities("tracks")
    require(entities("files") == tracks)
    getValue("genres").jsonArray
    for (field in listOf("lyrics", "waveforms")) require(getValue(field).jsonObject.keys.all { it in tracks })
    val versions = objects("tracks").associate { it.string("id") to it.string("mediaVersion") }
    for (file in objects("files")) {
        val digest = file.requiredText("fileHash")
        require(hash.matches(digest) && file.getValue("size").jsonPrimitive.long > 0)
        require(versions[file.string("id")].isNullOrEmpty() || versions[file.string("id")] == digest)
        file.requiredText("audioVersion")
        require(file.string("extension") in setOf("flac", "mp3"))
    }
    validatePersonal(tracks)
}

private fun JsonObject.validatePersonal(tracks: Set<String>) {
    getValue("settings").jsonObject
    require(get("recommendationsEnabled") in listOf(JsonPrimitive(true), JsonPrimitive(false)))
    getValue("libraryOrder").jsonObject.values.forEach { order -> order.jsonArray.forEach { require(it.jsonPrimitive.isString) } }
    val folders = entities("libraryFolders")
    val playlists = entities("playlists")
    val albums = entities("albums")
    val artists = entities("artists")
    val entities = mapOf("playlist" to playlists, "artist" to artists, "album" to albums)
    fun JsonObject.optionalRef(field: String, keys: Set<String>) {
        if (get(field) != null && get(field) != JsonNull) require(requiredText(field) in keys)
    }
    objects("libraryFolders").forEach { it.optionalRef("parentId", folders) }
    getValue("savedLibrary").jsonArray.forEach {
        val item = it.jsonObject
        require(item.requiredText("id") in entities.getValue(item.requiredText("kind")))
        item.optionalRef("folderId", folders)
    }
    fun checkTracks(ids: JsonElement) = require(ids.jsonArray.all { it.jsonPrimitive.isString && it.jsonPrimitive.content in tracks })
    checkTracks(getValue("recent"))
    val members = getValue("playlistTracks").jsonObject
    members.forEach { (key, ids) -> require(key in playlists); checkTracks(ids) }
    for (list in objects("playlists")) {
        list.requiredText("name")
        require(list.getValue("trackCount").jsonPrimitive.int == (members[list.string("id")]?.jsonArray?.size ?: 0))
    }
    getValue("playlistTrackAddedAt").jsonObject.forEach { (list, dates) ->
        require(list in playlists && dates.jsonObject.all { it.key in tracks && it.value.jsonPrimitive.isString })
    }
    getValue("mixes").jsonObject.values.forEach { mix ->
        require(mix.jsonObject.getValue("tracks").jsonArray.all { it.jsonObject.string("id") in tracks })
    }
    require(getValue("radio").jsonObject.getValue("tracks").jsonArray.all {
        it.jsonObject.getValue("track").jsonObject.string("id") in tracks
    })
    for (block in getValue("feed").jsonObject.getValue("blocks").jsonArray) {
        for ((key, ids) in entities + ("track" to tracks)) {
            block.jsonObject[key + "s"]?.let { values ->
                if (values != JsonNull) require(values.jsonArray.all { it.jsonObject.string("id") in ids })
            }
        }
    }
    validateAssets()
    for (asset in getValue("assets").jsonArray) {
        val (kind, id, type) = checkNotNull(assetPath.matchEntire(asset.jsonObject.string("path"))).destructured
        require(id in entities.getValue(kind.dropLast(1)) && (kind == "artists") == (type == "image"))
    }
}

internal fun JsonObject.replaceState(state: JsonObject, user: String): JsonObject {
    val versions = state.versions(user, requiredText("serverId"))
    require(versions.catalog == requiredText("catalogRevision"))
    if (state.getValue("user").jsonObject.requiredText("id") != user) throw BindingMismatch()
    val tracks = entities("tracks")
    val likes = state.getValue("favoriteIds").jsonArray
    val favorites = likes.mapTo(hashSetOf()) {
        require(it.jsonPrimitive.isString && it.jsonPrimitive.content in tracks)
        it.jsonPrimitive.content
    }
    require(favorites.size == likes.size)
    val assets = getValue("assets").jsonArray.filterNot { it.jsonObject.string("path").startsWith("api/playlists/") }
    val playlistAssets = state.getValue("playlistAssets").jsonArray
    require(playlistAssets.all { it.jsonObject.string("path").startsWith("api/playlists/") })
    val merged = JsonObject(this + personalFields.associateWith { state.getValue(it) } + mapOf(
        "stateRevision" to state.getValue("stateRevision"),
        "assets" to JsonArray(assets + playlistAssets),
        "tracks" to JsonArray(objects("tracks").map { track ->
            val favorite = JsonPrimitive(track.string("id") in favorites)
            if (track["isFavorite"] == favorite) track else track.with("isFavorite" to favorite)
        }),
    ))
    merged.validatePersonal(tracks)
    return merged
}
