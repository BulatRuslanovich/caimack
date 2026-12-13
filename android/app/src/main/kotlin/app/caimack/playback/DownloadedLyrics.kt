// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.playback

import app.caimack.storage.replaceFile
import app.caimack.api.Lyrics
import app.caimack.storage.sha256
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import retrofit2.Response

/** Durable lyrics for individual downloads, independent of the evictable page cache. */
class DownloadedLyrics(
    private val directory: File,
    private val json: Json,
    private val identity: () -> String?,
    private val downloadedIds: () -> Set<String>,
    private val fetch: suspend (String) -> Response<Lyrics>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val hasDownload: (String) -> Boolean = { it in downloadedIds() },
) {
    @Serializable
    private data class Entry(val lyrics: Lyrics, val checkedAt: Long)

    private fun file(owner: String, id: String) = File(File(directory, sha256(owner)), sha256(id) + ".json")
    private fun read(owner: String, id: String): Entry? =
        runCatching { json.decodeFromString<Entry>(file(owner, id).readText()) }.getOrNull()

    private fun available(owner: String?, id: String): Boolean =
        owner != null && identity() == owner && hasDownload(id)

    @Synchronized
    private fun save(owner: String, id: String, lyrics: Lyrics) {
        if (!available(owner, id)) return
        val target = file(owner, id)
        target.parentFile!!.mkdirs()
        replaceFile(target) { it.write(json.encodeToString(Entry(lyrics, clock())).encodeToByteArray()) }
    }

    suspend fun load(id: String, offline: Boolean = false, snapshot: () -> Lyrics? = { null }): Lyrics =
        load(id, offline, snapshot, fallbackOnFailure = true)

    private suspend fun load(
        id: String,
        offline: Boolean,
        snapshot: () -> Lyrics? = { null },
        fallbackOnFailure: Boolean,
    ): Lyrics = withContext(Dispatchers.IO) {
        val owner = identity()
        fun local(): Lyrics? {
            if (owner == null || identity() != owner) return null
            val synced = snapshot()
            val downloaded = if (available(owner, id)) read(owner, id)?.lyrics else null
            return if (identity() == owner) bestSavedLyrics(synced, downloaded) else null
        }
        if (offline) local()?.let { return@withContext it }
        val response = try {
            fetch(id)
        } catch (error: IOException) {
            if (fallbackOnFailure) local()?.let { return@withContext it }
            throw error
        }
        if (identity() != owner) throw IOException("Account changed while loading lyrics")
        if (!response.isSuccessful) {
            if (fallbackOnFailure && response.code() >= 500) local()?.let { return@withContext it }
            throw HttpException(response)
        }
        val lyrics = response.body() ?: Lyrics()
        if (available(owner, id)) {
            // A failed metadata write must not stop online playback or an audio download.
            try { save(owner!!, id, lyrics) } catch (_: IOException) { }
        }
        lyrics
    }

    /** Backfill existing downloads and retry missing/pending lyrics on reconnect. */
    suspend fun refresh(ids: Collection<String>): Boolean = withContext(Dispatchers.IO) {
        val owner = identity() ?: return@withContext false
        val folder = File(directory, sha256(owner))
        val retained = downloadedIds().mapTo(hashSetOf()) { sha256(it) + ".json" }
        if (identity() != owner) return@withContext false
        folder.listFiles()?.filter { it.extension == "json" && it.name !in retained }?.forEach { it.delete() }
        var pending = false
        for (id in ids.distinct()) {
            if (identity() != owner) return@withContext false
            if (!available(owner, id)) continue
            val cached = read(owner, id)
            val needsWords = cached == null || cached.lyrics.needsWordTiming()
            val freshness = if (needsWords) 15_000L else TimeUnit.HOURS.toMillis(1)
            if (cached != null && clock() - cached.checkedAt in 0 until freshness) {
                pending = pending || needsWords
                continue
            }
            try {
                val lyrics = load(id, offline = false, fallbackOnFailure = false)
                pending = pending || lyrics.needsWordTiming()
            } catch (_: IOException) {
                return@withContext false
            } catch (error: HttpException) {
                if (error.code() == 401 || error.code() >= 500) return@withContext false
            } catch (_: SerializationException) {
                // A malformed response for one track must not block the remaining downloads.
            }
        }
        pending
    }

    private fun Lyrics.needsWordTiming(): Boolean = source != "Manual" &&
        (lines.isEmpty() || lines.any { it.text.isNotBlank() && it.words.isEmpty() })
}

private fun bestSavedLyrics(synced: Lyrics?, downloaded: Lyrics?): Lyrics? {
    if (synced == null || downloaded == null) return synced ?: downloaded
    if (synced.source == "Manual") return synced
    if (downloaded.source == "Manual") return downloaded
    val syncedWithWords = synced.lines.count { it.words.isNotEmpty() }
    val downloadedWithWords = downloaded.lines.count { it.words.isNotEmpty() }
    return when {
        downloadedWithWords > syncedWithWords -> downloaded
        synced.lines.isEmpty() && (downloaded.lines.isNotEmpty() || synced.plain.isBlank()) -> downloaded
        else -> synced
    }
}
