// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.caimack.api.Track

internal data class QueueEntry(val key: Int, val track: Track)

/** Keeps occurrence identities and the dropped order through an asynchronous player update. */
internal class QueueOrderState(queue: List<Track>) {
    private var sequence = 0
    private var request = 0
    private var source = queue
    private var confirmed = queue.map { QueueEntry(sequence++, it) }
    private var indices = indexOfEntries(confirmed)
    var entries by mutableStateOf(confirmed)
        private set
    var pending by mutableStateOf<Int?>(null)
        private set
    var revision by mutableStateOf(0)
        private set

    private fun indexOfEntries(rows: List<QueueEntry>) = buildMap(rows.size) {
        rows.forEachIndexed { index, row -> put(row.key, index) }
    }

    /** Null means the order changed. Copy only if some metadata actually changed. */
    private fun List<QueueEntry>.refresh(queue: List<Track>): List<QueueEntry>? {
        if (size != queue.size) return null
        var changed: MutableList<QueueEntry>? = null
        for (index in this.indices) {
            val row = this[index]
            val track = queue[index]
            if (row.track === track) continue
            if (row.track.id != track.id) return null
            if (changed == null) changed = toMutableList()
            changed[index] = row.copy(track = track)
        }
        return changed ?: this
    }

    private fun reconcile(queue: List<Track>): List<QueueEntry> {
        // Most songs appear only once. Allocate a FIFO only for actual duplicates.
        val first = HashMap<String, QueueEntry>(confirmed.size)
        val repeats = mutableMapOf<String, ArrayDeque<QueueEntry>>()
        for (row in confirmed) {
            val id = row.track.id
            if (first.putIfAbsent(id, row) != null) repeats.getOrPut(id) { ArrayDeque() }.addLast(row)
        }
        return queue.map { track ->
            val old = first.remove(track.id) ?: repeats[track.id]?.removeFirstOrNull()
            if (old != null && old.track === track) old else QueueEntry(old?.key ?: sequence++, track)
        }
    }

    fun sync(queue: List<Track>) {
        if (queue === source) return
        source = queue
        val refreshed = confirmed.refresh(queue)
        if (refreshed != null) {
            // Metadata refreshes preserve the index and any unconfirmed drag or swipe.
            if (refreshed === confirmed) return
            entries = if (entries === confirmed) refreshed else entries.map { row ->
                refreshed.getOrNull(sourceIndex(row.key)) ?: row
            }
            confirmed = refreshed
            return
        }
        confirmed = if (entries === confirmed) reconcile(queue) else entries.refresh(queue) ?: reconcile(queue)
        indices = indexOfEntries(confirmed)
        entries = confirmed
        pending = null
        revision++
    }

    fun sourceIndex(key: Int): Int = indices[key] ?: -1

    fun visibleIndex(sourceIndex: Int): Int {
        val key = confirmed.getOrNull(sourceIndex)?.key ?: return -1
        return if (entries.getOrNull(sourceIndex)?.key == key) sourceIndex else entries.indexOfFirst { it.key == key }
    }

    fun remove(key: Int): Int? {
        val index = sourceIndex(key)
        if (pending != null || index < 0) return null
        entries = entries.filterNot { it.key == key }
        pending = ++request
        return index
    }

    fun duplicateNext(key: Int, currentIndex: Int): Track? {
        if (pending != null || currentIndex !in confirmed.indices) return null
        val track = confirmed.getOrNull(sourceIndex(key))?.track ?: return null
        entries = entries.toMutableList().apply { add(currentIndex + 1, QueueEntry(sequence++, track)) }
        pending = ++request
        return track
    }

    fun move(key: Int, target: Int) {
        if (pending != null) return
        val from = entries.indexOfFirst { it.key == key }
        val to = entries.indexOfFirst { it.key == target }
        if (from >= 0 && to >= 0 && from != to) {
            entries = entries.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    fun commit(key: Int): Pair<Int, Int>? {
        val from = sourceIndex(key)
        val to = entries.indexOfFirst { it.key == key }
        if (from < 0 || to < 0 || from == to) return null
        if (entries.size == confirmed.size && entries.indices.all { entries[it].track.id == confirmed[it].track.id }) {
            confirmed = entries
            indices = indexOfEntries(confirmed)
            return null
        }
        pending = ++request
        return from to to
    }

    fun cancel() {
        entries = confirmed
        pending = null
    }
}
