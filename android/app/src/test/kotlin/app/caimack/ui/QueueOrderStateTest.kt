// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.Track
import org.junit.Assert.*
import org.junit.Test

class QueueOrderStateTest {
    private fun track(id: String) = Track(id, id, "artist", "Artist", durationSeconds = 180)

    @Test fun metadataRefreshReusesUnchangedRowsAndKeepsThePlayingOccurrenceDuringADrag() {
        val source = listOf(track("a"), track("b"), track("a"))
        val order = QueueOrderState(source)
        val original = order.entries
        order.sync(source.toList())
        assertSame(original, order.entries)
        order.move(original.last().key, original.first().key)
        assertEquals(0, order.visibleIndex(2))
        order.sync(listOf(source[0], source[1], source[2].copy(title = "Second a")))
        assertSame(original[0], order.entries[1])
        assertSame(original[1], order.entries[2])
        assertEquals("Second a", order.entries[0].track.title)
        assertEquals(0, order.visibleIndex(2))
        assertEquals(0, order.revision)
        order.cancel()
        assertEquals(2, order.visibleIndex(2))
        assertEquals("Second a", order.entries[2].track.title)
    }

    @Test fun externalReorderReusesDuplicateKeysInOrderAndAssignsNewOnesOnlyWhenNeeded() {
        val order = QueueOrderState(listOf(track("a"), track("b"), track("a"), track("c")))
        val keys = order.entries.map { it.key }
        order.sync(listOf(track("c"), track("a"), track("a"), track("a")))
        assertEquals(listOf(keys[3], keys[0], keys[2]), order.entries.take(3).map { it.key })
        assertFalse(order.entries.last().key in keys)
        assertEquals(-1, order.sourceIndex(keys[1]))
        assertEquals(-1, order.visibleIndex(4))
        assertEquals(1, order.revision)
    }

    @Test fun dropKeepsTheOccurrenceAtItsDestinationBeforeAndAfterPlayerConfirmation() {
        val source = listOf(track("a"), track("b"), track("c"), track("d"))
        val order = QueueOrderState(source)
        val key = order.entries.last().key
        order.move(key, order.entries.first().key)
        val landed = order.entries.map { it.key }
        assertEquals(3 to 0, order.commit(key))
        assertEquals(key, order.entries.first().key)
        assertEquals(3, order.sourceIndex(key))
        // Progress/metadata snapshots still carry the previous queue while the
        // move command is in flight. They must not roll the row back.
        order.sync(source.map { it.copy(isFavorite = true) })
        assertEquals(landed, order.entries.map { it.key })
        assertNotNull(order.pending)
        order.sync(listOf(source[3], source[0], source[1], source[2]))
        assertEquals(landed, order.entries.map { it.key })
        assertEquals(0, order.sourceIndex(key))
        assertNull(order.pending)
    }

    @Test fun duplicateTracksKeepSeparateOccurrenceKeysAfterConfirmation() {
        val source = listOf(track("a"), track("b"), track("a"), track("c"))
        val order = QueueOrderState(source)
        val key = order.entries[2].key
        val other = order.entries[0].key
        order.move(key, other)
        order.commit(key)
        val landed = order.entries.map { it.key }
        order.sync(listOf(source[2], source[0], source[1], source[3]))
        assertEquals(landed, order.entries.map { it.key })
        assertEquals(key, order.entries[0].key)
        assertEquals(other, order.entries[1].key)
    }

    @Test fun cancellationOrFailureRestoresConfirmedOrderWithoutChangingKeys() {
        val order = QueueOrderState(listOf(track("a"), track("b"), track("c")))
        val original = order.entries
        order.move(original[2].key, original[0].key)
        order.commit(original[2].key)
        order.cancel()
        assertEquals(original, order.entries)
        assertNull(order.pending)
    }

    @Test fun swappingAdjacentIdenticalTracksKeepsTheirNewIdentityOrderWithoutACommand() {
        val order = QueueOrderState(listOf(track("a"), track("a"), track("b")))
        val first = order.entries[0].key
        val second = order.entries[1].key
        order.move(second, first)
        assertNull(order.commit(second))
        assertEquals(second, order.entries.first().key)
        assertEquals(0, order.sourceIndex(second))
        assertEquals(1, order.sourceIndex(first))
        assertNull(order.pending)
    }

    @Test fun playNextInsertsANewOccurrenceAndKeepsTheOriginalKeyThroughConfirmation() {
        val source = listOf(track("a"), track("b"), track("c"))
        val order = QueueOrderState(source)
        val original = order.entries.last().key

        assertEquals(source.last(), order.duplicateNext(original, currentIndex = 0))
        val duplicate = order.entries[1].key
        assertNotEquals(original, duplicate)
        assertEquals(original, order.entries.last().key)
        assertNull(order.remove(original))

        order.sync(listOf(source[0], source[2], source[1], source[2]))
        assertEquals(1, order.sourceIndex(duplicate))
        assertEquals(3, order.sourceIndex(original))
        assertNull(order.pending)
    }

    @Test fun removingTheFirstDuplicatePreservesTheSecondOccurrence() {
        val source = listOf(track("a"), track("b"), track("b"))
        val order = QueueOrderState(source)
        val removed = order.entries[1].key
        val kept = order.entries[2].key

        assertEquals(1, order.remove(removed))
        assertEquals(kept, order.entries[1].key)
        order.sync(source.dropLast(1))
        assertEquals(-1, order.sourceIndex(removed))
        assertEquals(1, order.sourceIndex(kept))
        assertNull(order.pending)
    }
}
