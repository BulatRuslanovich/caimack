// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.api.PlaylistDetail
import app.caimack.api.Track
import kotlinx.serialization.json.*

data class LocalLibrary(
    val account: String? = null,
    val sources: Map<String, String> = emptyMap(),
    val syncedTracks: List<Track> = emptyList(),
    val collections: Map<Pair<String, String>, Int> = emptyMap(),
    val availableTracks: List<Track> = emptyList(),
) {
    val trackIds: Set<String> get() = sources.keys
}

/** Build once per catalog change; rows only need constant-time membership lookups. */
internal fun collectionAvailability(tracks: List<Track>, playlists: List<PlaylistDetail>,
    syncedMembership: JsonObject?): Map<Pair<String, String>, Int> = buildMap {
    val ids = hashSetOf<String>()
    fun count(kind: String, id: String) {
        val key = kind to id
        put(key, getOrDefault(key, 0) + 1)
    }
    for (track in tracks) {
        if (!ids.add(track.id)) continue
        track.albumId?.let { count("album", it) }
        count("artist", track.artistId)
        track.artists.orEmpty().distinctBy { it.id }.forEach {
            if (it.id != track.artistId) count("artist", it.id)
        }
    }
    for (playlist in playlists) {
        if (playlist.id in syncedMembership.orEmpty()) continue
        val available = playlist.tracks.count { it.id in ids }
        if (available > 0) put("playlist" to playlist.id, available)
    }
    syncedMembership.orEmpty().forEach { (id, members) ->
        val available = (members as? JsonArray).orEmpty().count { it.jsonPrimitive.content in ids }
        if (available > 0) put("playlist" to id, available)
    }
}
