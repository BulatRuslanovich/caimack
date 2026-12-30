// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import kotlin.random.Random

private const val PRESERVE_QUEUE = "app.caimack.PRESERVE_QUEUE"

/** Restores and transfers already contain the chosen playback order and history. */
internal fun preserveQueue(items: List<MediaItem>): List<MediaItem> = items.mapIndexed { index, item ->
    if (index != 0) item else item.buildUpon().setRequestMetadata(
        item.requestMetadata.buildUpon().setExtras(Bundle(item.requestMetadata.extras ?: Bundle.EMPTY).apply {
            putBoolean(PRESERVE_QUEUE, true)
        }).build(),
    ).build()
}

// Shuffle is materialized in the timeline, so both local and Connect commands can remove one range.
internal fun Player.clearUpcomingItems() {
    val first = currentMediaItemIndex + 1
    if (first in 1 until mediaItemCount) removeMediaItems(first, mediaItemCount)
}

internal fun List<Int>.isQueueOrder(size: Int): Boolean {
    if (this.size != size) return false
    val seen = BooleanArray(size)
    for (index in this) {
        if (index !in seen.indices || seen[index]) return false
        seen[index] = true
    }
    return true
}

internal fun orderedQueue(items: List<MediaItem>, index: Int, order: List<Int>?): Pair<List<MediaItem>, Int> {
    if (order == null) return items to index
    val valid = order.takeIf { it.isQueueOrder(items.size) }
    return preserveQueue(valid?.map(items::get) ?: items) to (valid?.indexOf(index) ?: index)
}

/** The visible playlist is the playback order, including while shuffle is enabled. */
@OptIn(UnstableApi::class)
internal class QueuePlayback(private val player: ExoPlayer, private val random: Random = Random.Default) : Player.Listener {
    private var windows = windowIds()
    private var original = windows
    private var editing = false

    init { player.addListener(this) }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (editing || reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) return
        val next = windowIds()
        val previous = windows.toSet()
        val replaced = next.isNotEmpty() && next.none(previous::contains)
        windows = next
        if (replaced) {
            original = next
            val preserved = player.getMediaItemAt(0).requestMetadata.extras?.getBoolean(PRESERVE_QUEUE) == true
            if (!preserved) {
                val current = player.currentMediaItemIndex.coerceIn(next.indices)
                val tail = (current + 1 until next.size).toList() + (0 until current).toList()
                reorder(listOf(current) + if (player.shuffleModeEnabled) tail.shuffled(random) else tail)
            }
        } else if (!player.shuffleModeEnabled) {
            original = next
        } else {
            val surviving = next.toSet()
            original = original.filter(surviving::contains) + next.filterNot(original.toSet()::contains)
        }
        useVisibleOrder()
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        if (editing) return
        val ids = windowIds()
        if (ids.isEmpty()) return
        val current = player.currentMediaItemIndex.coerceIn(ids.indices)
        val order = if (shuffleModeEnabled) {
            original = ids
            // Start a new shuffled queue from every occurrence, including the
            // old history. The playing source stays first and keeps its position.
            listOf(current) + ids.indices.filter { it != current }.shuffled(random)
        } else {
            val rank = original.withIndex().associate { it.value to it.index }
            val start = rank[ids[current]] ?: 0
            val upcoming = (current + 1 until ids.size).sortedBy {
                ((rank[ids[it]] ?: original.size) - start - 1 + original.size) % original.size
            }
            (0..current).toList() + upcoming
        }
        reorder(order)
    }

    fun originalOrder(): List<Int> {
        val positions = windows.withIndex().associate { it.value to it.index }
        return original.mapNotNull(positions::get)
    }

    fun restoreOrder(order: List<Int>) {
        if (order.isQueueOrder(windows.size)) original = order.map(windows::get)
    }

    fun replaceSources(start: Int, items: List<MediaItem>) {
        if (items.isEmpty()) return
        val before = windowIds()
        editing = true
        try {
            player.replaceMediaItems(start, start + items.size, items)
            windows = windowIds()
            val relocated = before.zip(windows).toMap()
            original = original.mapNotNull(relocated::get)
            useVisibleOrder()
        } finally {
            editing = false
        }
    }

    fun jumpTo(index: Int, removePrevious: Boolean = false) {
        if (index !in 0 until player.mediaItemCount) return
        val current = player.currentMediaItemIndex
        if (removePrevious) {
            if (index <= current) return
            // Seek first so removing the prefix keeps the selected source active.
            player.seekTo(index, 0)
            player.removeMediaItems(0, index)
            player.play()
            return
        }
        // A swipe follows the existing neighbours. Reinserting the previous
        // entry at the current slot turns A -> B -> C into A -> C -> B, so the
        // next back swipe returns to C forever instead of reaching A.
        if (index == player.previousMediaItemIndex || index == player.nextMediaItemIndex) {
            player.seekTo(index, 0)
            player.play()
            return
        }
        val destination = when {
            index == current -> index
            current < 0 -> 0
            index > current -> current + 1
            else -> current
        }
        // Only the previous current entry becomes history. Entries between it
        // and the chosen song remain upcoming, in their existing order.
        if (index != destination) player.moveMediaItem(index, destination)
        player.seekTo(destination, 0)
        player.play()
    }

    private fun windowIds(): List<Any> {
        val window = Timeline.Window()
        return (0 until player.currentTimeline.windowCount).map { player.currentTimeline.getWindow(it, window).uid }
    }

    private fun reorder(order: List<Int>) {
        if (order.indices.all { order[it] == it }) {
            useVisibleOrder()
            return
        }
        val before = windowIds()
        val items = order.map(player::getMediaItemAt)
        val current = player.currentMediaItemIndex
        val target = order.indexOf(current)
        editing = true
        try {
            if (current != target) player.moveMediaItem(current, target)
            // Keep the current source/buffer alive. Replacing only the upcoming
            // tail also avoids hundreds of individual moves for large queues.
            player.removeMediaItems(target + 1, player.mediaItemCount)
            player.addMediaItems(items.drop(target + 1))
            val after = windowIds()
            val relocated = order.withIndex().associate { (position, source) -> before[source] to after[position] }
            original = original.mapNotNull(relocated::get)
            useVisibleOrder()
        } finally {
            windows = windowIds()
            editing = false
        }
    }

    private fun useVisibleOrder() {
        if (!player.shuffleModeEnabled) return
        val timeline = player.currentTimeline
        var next = timeline.getFirstWindowIndex(true)
        var expected = 0
        while (next == expected && expected < player.mediaItemCount) {
            expected++
            next = timeline.getNextWindowIndex(next, Player.REPEAT_MODE_OFF, true)
        }
        if (expected != player.mediaItemCount) {
            player.setShuffleOrder(DefaultShuffleOrder(IntArray(player.mediaItemCount) { it }, 0L))
        }
    }
}
