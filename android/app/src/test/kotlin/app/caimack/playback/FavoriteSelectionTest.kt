// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.Paged
import app.caimack.api.Track
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FavoriteSelectionTest {
    private fun song(id: Int) = Track("$id", "Song", "artist", "Artist", durationSeconds = 12)
    private fun page(total: Int, index: Int, size: Int): Paged<Track> {
        val from = (index - 1) * size
        return Paged((from until minOf(total, from + size)).map(::song), total, index, size)
    }

    @Test fun exactBoundariesAndServerCap() = runBlocking {
        for (total in listOf(0, 1, 100, 101, 200, 201, 400, 537, 5000)) {
            for (cap in listOf(100, 200)) {
                var calls = 0
                val result = favoritePages(ALL_FAVORITES) { index, requested ->
                    assertEquals(200, requested)
                    assertEquals(++calls, index)
                    page(total, index, cap)
                }
                assertEquals((0 until total).map(Int::toString), result.map { it.id })
                assertEquals(maxOf(1, (total + cap - 1) / cap), calls)
            }
        }
    }

    @Test fun mixIsNotCountedAgainstFavoriteLimit() = runBlocking {
        val daily = (490 until 500).map(::song) + (1200 until 1220).map(::song)
        for ((limit, expected) in listOf(500 to 520, ALL_FAVORITES to 1220)) {
            var calls = 0
            val favorites = favoritePages(limit) { index, size -> calls++; page(1200, index, size) }
            assertEquals(if (limit == 500) 3 else 6, calls)
            val selected = automaticSelection(favorites, daily)
            assertEquals(expected, selected.size)
            assertEquals("0", selected.first().id)
        }
    }

    @Test fun inconsistentPagesRestartExactlyOnce() = runBlocking {
        for (error in 0..5) {
            var attempts = 0
            val result = runCatching {
                favoritePages(ALL_FAVORITES) { index, size ->
                    attempts++
                    val next = page(201, index, size)
                    if (index == 1) next else when (error) {
                        0 -> next.copy(items = listOf(song(0)))
                        1 -> next.copy(page = 1)
                        2 -> next.copy(items = emptyList())
                        3 -> next.copy(total = 202)
                        4 -> next.copy(pageSize = 100)
                        else -> throw IOException()
                    }
                }
            }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(if (error == 5) 2 else 4, attempts)
        }
    }

    @Test fun ownerChangesStopPagination() = runBlocking {
        var active = true
        val result = runCatching {
            favoritePages(500, { active }) { index, size ->
                active = false
                page(1200, index, size)
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test fun onlyExplicitAllAndUnpinnedAutomaticFiles() {
        assertEquals(100, favoriteLimit(-1))
        assertEquals(100, favoriteLimit(10))
        assertEquals(favoriteLimits, favoriteLimits.map(::favoriteLimit))
        val automatic = setOf("liked", "mix", "manual", "full", "old")
        assertEquals(setOf("old"), obsoleteAutomatic(automatic, setOf("liked", "mix"), setOf("manual"), setOf("full")))
        assertTrue(obsoleteAutomatic(automatic, emptySet(), emptySet(), emptySet()).isEmpty())
    }
}
