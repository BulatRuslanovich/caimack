// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

internal fun matchesCollection(collection: List<String>, queue: List<String>, current: String?, automatic: Set<String> = emptySet()): Boolean {
    if (current == null || collection.isEmpty() || collection.size > queue.size) return false
    if (automatic.isEmpty() && collection.size != queue.size) return false
    if (current !in collection) return false
    if (collection == queue) return true

    val counts = HashMap<String, Int>(collection.size)
    for (id in collection) counts[id] = (counts[id] ?: 0) + 1
    var remaining = collection.size
    for (id in queue) {
        val count = counts[id]
        if (count == null && id in automatic) continue
        // Keep exhausted members in the map so an extra occurrence still fails.
        if (count == null || count == 0) return false
        counts[id] = count - 1
        remaining--
    }
    return remaining == 0
}
