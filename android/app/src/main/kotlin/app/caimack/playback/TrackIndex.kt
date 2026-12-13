// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.Track

/** Keep complete metadata for the active and incoming queues while bounding unrelated browsing. */
class TrackIndex(private val owner: () -> String?) {
    private var account: String? = null
    private var queue = emptyMap<String, Track>()
    private var incoming = emptyMap<String, Track>()
    private val recent = object : LinkedHashMap<String, Track>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Track>) = size > 512
    }

    @Synchronized fun refreshOwner() {
        val key = owner()
        if (key == account) return
        account = key
        queue = emptyMap()
        incoming = emptyMap()
        recent.clear()
    }

    @Synchronized operator fun get(id: String): Track? {
        refreshOwner()
        return incoming[id] ?: queue[id] ?: recent[id]
    }

    @Synchronized operator fun set(id: String, track: Track) {
        refreshOwner()
        recent[id] = track
    }

    @Synchronized fun stage(tracks: List<Track>) {
        refreshOwner()
        incoming = tracks.associateBy { it.id }
    }

    @Synchronized fun commit(tracks: List<Track>) {
        refreshOwner()
        queue = tracks.associateBy { it.id }
        if (queue.keys.containsAll(incoming.keys)) incoming = emptyMap()
    }
}
