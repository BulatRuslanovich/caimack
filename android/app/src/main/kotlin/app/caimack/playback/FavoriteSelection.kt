// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.CaimackApi
import app.caimack.api.CatalogRead
import app.caimack.api.Paged
import app.caimack.api.Track
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val ALL_FAVORITES = 0
internal val favoriteLimits = listOf(50, 100, 200, 500, 1000, ALL_FAVORITES)
internal fun favoriteLimit(value: Int) = value.takeIf { it in favoriteLimits } ?: 100

private class ChangedSelection : IOException("Favorites changed during pagination")

internal suspend fun CaimackApi.favoriteSelection(limit: Int, active: () -> Boolean) =
    favoritePages(limit, active) { page, size -> favorites(page, size, CatalogRead.NetworkOnly) }

/** Only a coherent prefix may be used for enqueueing, pinning or pruning. */
internal suspend fun favoritePages(
    limit: Int,
    active: () -> Boolean = { true },
    load: suspend (Int, Int) -> Paged<Track>,
): List<Track> {
    require(limit >= 0)
    val size = if (limit == ALL_FAVORITES) 200 else minOf(200, limit)
    suspend fun checkOwner() {
        currentCoroutineContext().ensureActive()
        if (!active()) throw CancellationException("Favorite download stopped")
    }
    suspend fun collect(): List<Track> {
        val tracks = linkedMapOf<String, Track>()
        var first: Paged<Track>? = null
        var page = 1
        while (true) {
            checkOwner()
            val response = load(page, size)
            checkOwner()
            val header = first ?: response.also { first = it }
            val total = header.total
            if (response.page != page || response.pageSize !in 1..size || total < 0 ||
                response.pageSize != header.pageSize || response.total != total ||
                response.items.size != minOf(header.pageSize, total - tracks.size)) throw ChangedSelection()
            for (track in response.items) {
                if (track.id.isBlank() || tracks.put(track.id, track) != null) throw ChangedSelection()
            }
            val target = if (limit == ALL_FAVORITES) total else minOf(limit, total)
            if (tracks.size >= target) return tracks.values.take(target)
            page++
        }
    }
    return try { collect() } catch (_: ChangedSelection) { collect() }
}

internal fun automaticSelection(liked: List<Track>, daily: List<Track>) = (liked + daily).distinctBy { it.id }

internal fun obsoleteAutomatic(
    automatic: Set<String>, wanted: Set<String>, pinned: Set<String>, retained: Set<String>,
): Set<String> = if (wanted.isEmpty()) emptySet() else automatic - wanted - pinned - retained
