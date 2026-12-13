// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.Paged

internal fun <T> List<T>.browserSlice(page: Int, size: Int): List<T> {
    val start = (page.toLong() * size).coerceIn(0, this.size.toLong()).toInt()
    return subList(start, (start.toLong() + size).coerceAtMost(this.size.toLong()).toInt())
}

internal suspend fun <T> browserPage(page: Int, size: Int, load: suspend (Int) -> Paged<T>): List<T> {
    if (page < 0 || size <= 0) return emptyList()
    val first = load(1)
    val from = page.toLong() * size
    if (from >= first.total || first.pageSize <= 0) return emptyList()
    val end = minOf(first.total.toLong(), from + size)
    var next = (from / first.pageSize).toInt() + 1
    return buildList {
        while ((next - 1L) * first.pageSize < end) {
            val result = if (next == 1) first else load(next)
            if (result.items.isEmpty() || result.page != next) break
            val start = (next - 1L) * first.pageSize
            val offset = (from - start).coerceAtLeast(0).toInt()
            addAll(result.items.drop(offset).take((end - start - offset).toInt()))
            next++
        }
    }
}
