// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.sync

import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*

private val separators = Regex("""[\s.,():;–—‐‑−\[\]{}-]+""")
private val featuring = Regex("""(^| )(ft|featuring)(?= |$)""")
private val spaces = Regex(" +")
private fun String.literal() = trim().lowercase().replace(spaces, " ")
private fun String.searchKey() = replace('ё', 'е').replace(separators, " ")
    .replace(featuring, "$1feat").trim().ifEmpty { this }

private fun String.oneEdit(term: String): Boolean {
    val delta = length - term.length
    if (delta !in -1..1) return false
    var i = 0
    while (i < minOf(length, term.length) && this[i] == term[i]) i++
    return when (delta) {
        1 -> regionMatches(i + 1, term, i, term.length - i)
        -1 -> regionMatches(i, term, i + 1, length - i)
        else -> i == length || regionMatches(i + 1, term, i + 1, length - i - 1) ||
            (i + 1 < length && this[i] == term[i + 1] && this[i + 1] == term[i] &&
                regionMatches(i + 2, term, i + 2, length - i - 2))
    }
}

/** Search fields are built once per category and account snapshot. */
internal class CatalogSearchIndex(private val view: CatalogView) {
    private class Entry(val item: JsonObject, shared: MutableMap<String, String>) {
        val name = item.string("title").ifEmpty { item.string("name") }.literal()
        val title = name.searchKey()
        val metadata = buildList {
            fun addField(raw: String) {
                if (raw.isBlank()) return
                val value = shared.getOrPut(raw) { raw.literal().searchKey() }
                if (value !in this) add(value)
            }
            addField(item.string("artistName"))
            addField(item.string("albumTitle"))
            addField(item.string("genreName"))
            for (credit in item.objects("artists")) addField(credit.string("name"))
        }
    }

    private val categories = ConcurrentHashMap<String, List<Entry>>()
    private val order = compareBy<Pair<Int, Entry>> { it.first }.thenBy { it.second.name }
        .thenBy { it.second.item.string("id") }

    private fun find(kind: String, query: String, ranked: Boolean = true): List<Pair<Int, Entry>> {
        val literal = query.literal()
        val key = literal.searchKey()
        if (ranked && literal.codePointCount(0, literal.length) < 2) return emptyList()
        val fuzzy = key.length in 5..32 && key.all(Char::isLetterOrDigit)
        val word = " $key"
        val entries = categories.computeIfAbsent(kind) {
            val items = if (kind == "tracks") view.tracks else view.data.objects(kind)
            // Albums, genres and credits repeat across many recordings.
            val shared = hashMapOf<String, String>()
            items.map { item -> Entry(item, shared) }
        }
        val hits = entries.mapNotNull { entry ->
            val score = when {
                entry.name == literal -> -1
                entry.title == key -> 0
                entry.title.startsWith(key) -> 1
                word in entry.title -> 2
                key in entry.title -> 3
                fuzzy && entry.title.oneEdit(key) -> 4
                entry.metadata.any { key in it || (fuzzy && it.oneEdit(key)) } -> 5
                else -> return@mapNotNull null
            }
            score to entry
        }
        return if (ranked) hits.sortedWith(order) else hits
    }

    fun items(kind: String, query: String, ranked: Boolean = true) = find(kind, query, ranked).map { it.second.item }

    fun preview(query: String, limit: Int) = buildJsonObject {
        var best = Int.MAX_VALUE
        for (type in listOf("Artist", "Album", "Track", "Genre", "Playlist")) {
            val field = type.lowercase()
            val kind = field + "s"
            val hits = find(kind, query)
            put(kind, JsonArray(hits.take(limit).map { it.second.item }))
            val (score, entry) = hits.firstOrNull() ?: continue
            if (type != "Playlist" && score < best) {
                best = score
                put("top", buildJsonObject {
                    put("kind", type)
                    put(field, entry.item)
                })
            }
        }
    }
}
