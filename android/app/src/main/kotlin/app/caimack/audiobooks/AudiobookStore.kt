// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 Bulat Ruslanovich

package app.caimack.audiobooks

import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.core.net.toUri
import androidx.core.util.readText
import androidx.core.util.writeText
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.HttpException
import retrofit2.Response

internal data class AudiobookAccount(val server: HttpUrl, val user: String) {
    fun endpoint(vararg segments: String): HttpUrl = server.newBuilder()
        .addPathSegments("api/audiobooks").apply { segments.forEach { addPathSegment(it) } }.build()
}

data class AudiobookCatalog(
    val books: List<Audiobook> = emptyList(),
    val downloaded: Set<String> = emptySet(),
    val downloading: Map<String, Float> = emptyMap(),
    val failedDownloads: Set<String> = emptySet(),
    val ready: Boolean = false,
    val online: Boolean = true,
    val artworkRevision: Long = 0,
)

@Serializable
private data class AudiobookCache(
    val books: List<Audiobook> = emptyList(),
    val downloads: Map<String, List<String>> = emptyMap(),
    val generations: Map<String, String> = emptyMap(),
    val pendingProgress: Map<String, AudiobookProgress> = emptyMap(),
    val pendingSaves: Map<String, Boolean> = emptyMap(),
)

@Serializable
private data class AudiobookStatus(
    val progress: Map<String, AudiobookProgress>,
    val saved: Set<String>,
    val pendingProgress: Map<String, AudiobookProgress>,
    val pendingSaves: Map<String, Boolean>,
    val savedAtMs: Map<String, Long> = emptyMap(),
)

internal class AudiobookStore(
    private val directory: File,
    private val json: Json,
    private val http: OkHttpClient,
    private val api: AudiobookApi,
    private val scope: CoroutineScope,
    private val currentAccount: () -> AudiobookAccount?,
    accounts: Flow<AudiobookAccount?>,
    private val enabled: () -> Boolean,
) {
    private val lock = Mutex()
    private val refreshLock = Mutex()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val catalogRequested = AtomicBoolean(false)
    private val current = MutableStateFlow(AudiobookCatalog())
    val state = current.asStateFlow()

    @Volatile private var loaded: AudiobookAccount? = null
    @Volatile private var cache = AudiobookCache()
    private val transfers = java.util.concurrent.ConcurrentHashMap<Pair<AudiobookAccount, String>, kotlinx.coroutines.Job>()
    private var metadata = AudiobookCache()
    private var status: AudiobookStatus? = null
    @Volatile private var serverClock: Pair<AudiobookAccount, Long>? = null
    @Volatile private var lastCatalogRefresh: Pair<AudiobookAccount, Long>? = null
    private val downloadJobs = mutableSetOf<Pair<AudiobookAccount, String>>()

    init {
        scope.launch {
            accounts.collectLatest { account ->
                transfers.forEach { (key, job) -> if (key.first != account) job.cancel() }
                lock.withLock { load(account) }
                if (account == null) return@collectLatest
                var initial = true
                while (true) {
                    val requested = catalogRequested.getAndSet(false)
                    refresh(account, initial || requested)
                    initial = false
                    val pending = lock.withLock { cache.pendingProgress.isNotEmpty() || cache.pendingSaves.isNotEmpty() }
                    if (pending) {
                        withTimeoutOrNull(PENDING_RETRY_MS) { requests.receive() }
                    } else {
                        requests.receive()
                    }
                }
            }
        }
    }

    fun requestRefresh() {
        catalogRequested.set(true)
        requests.trySend(Unit)
    }

    fun requestRefreshIfStale() {
        if (!enabled()) return
        val account = currentAccount() ?: return
        val last = lastCatalogRefresh
        if (last?.first == account && SystemClock.elapsedRealtime() - last.second < CATALOG_FRESH_MS) return
        requestRefresh()
    }

    suspend fun refreshForPlayback(account: AudiobookAccount, id: String) {
        withTimeoutOrNull(1800) {
            try {
                val book = absentIfGone { timed(account) { api.book(account.endpoint(id)) } } ?: return@withTimeoutOrNull
                lock.withLock {
                    if (currentAccount() != account) return@withLock
                    load(account)
                    val known = cache.books.firstOrNull { it.id == id }
                    val merged = book.withLatestProgress(known?.progress)
                    val books = if (known == null) cache.books + merged else cache.books.map { if (it.id == id) merged else it }
                    persist(account, cache.copy(books = books))
                    current.update { it.copy(ready = true, online = true) }
                }
            } catch (error: IOException) {
                // The cached chapter and pending local progress remain available.
            } catch (_: HttpException) {
            }
        }
    }

    fun checkpointTime(account: AudiobookAccount, after: Long = 0): Long =
        (System.currentTimeMillis() + (serverClock?.takeIf { it.first == account }?.second ?: 0))
            .coerceAtLeast(after + 1)

    fun remote(account: AudiobookAccount, path: String): HttpUrl =
        account.server.newBuilder()
            .addEncodedPathSegments(path.substringBefore('?').trimStart('/'))
            .encodedQuery(path.substringAfter('?', "").ifEmpty { null })
            .build()

    fun cover(book: Audiobook): String? {
        val account = currentAccount() ?: return null
        val path = book.coverUrl ?: return null
        val folder = bookDirectory(account, book.id)
        val file = coverFile(folder, path)
        if (file.isFile) return file.toUri().toString()
        if (!state.value.online && book.id in state.value.downloaded) {
            folder.listFiles()?.firstOrNull { it.name == "cover" || it.name.startsWith("cover-") }
                ?.let { return it.toUri().toString() }
        }
        return remote(account, path).toString()
    }

    fun audio(account: AudiobookAccount, book: Audiobook, chapter: AudiobookChapter): Uri {
        val local = chapterFile(bookDirectory(account, book.id), chapter)
        return if (local.isFile && local.length() == chapter.sizeBytes) local.toUri()
        else remote(account, chapter.streamUrl).toString().toUri()
    }

    suspend fun checkpoint(account: AudiobookAccount, id: String, progress: AudiobookProgress, basedOn: Long) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (currentAccount() != account) return@withLock
            load(account)
            val known = state.value.books.firstOrNull { it.id == id }?.progress
            if (known != null && known.updatedAtMs > basedOn) return@withLock
            persist(account, cache.copy(pendingProgress = cache.pendingProgress + (id to progress)))
            requests.trySend(Unit)
        }
    }

    fun setSaved(id: String, saved: Boolean) {
        if (!enabled()) return
        val account = currentAccount() ?: return
        scope.launch {
            try {
                lock.withLock {
                    if (currentAccount() != account) return@withLock
                    load(account)
                    val savedAt = if (saved) System.currentTimeMillis() else null
                    val books = cache.books.map { if (it.id == id) it.copy(savedAtMs = savedAt) else it }
                    persist(account, cache.copy(books = books, pendingSaves = cache.pendingSaves + (id to saved)))
                    requests.trySend(Unit)
                }
            } catch (error: IOException) {
                Log.w("Caimack", "Could not save audiobook library change", error)
            }
        }
    }

    fun download(book: Audiobook) {
        if (!enabled()) return
        val account = currentAccount() ?: return
        scope.launch {
            val key = account to book.id
            val started = lock.withLock {
                if (!enabled() || currentAccount() != account || !downloadJobs.add(key)) return@withLock false
                load(account)
                current.update { it.copy(downloading = it.downloading + (book.id to 0f), failedDownloads = it.failedDownloads - book.id) }
                true
            }
            if (!started) return@launch

            transfers[key] = coroutineContext[kotlinx.coroutines.Job]!!
            val parent = accountDirectory(account)
            val version = sha256(json.encodeToString(book.chapters))
            val base = sha256(book.id)
            val generation = "$base-$version"
            val staging = File(parent, generation)
            try {
                if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Could not create audiobook download directory")
                val total = book.chapters.sumOf { it.sizeBytes }.coerceAtLeast(1L)
                var bytes = 0L
                var lastPercent = 0
                for (chapter in book.chapters) {
                    if (!enabled()) throw CancellationException("Audiobooks disabled")
                    if (currentAccount() != account) throw IOException("Audiobook account changed")
                    val completed = chapterFile(staging, chapter)
                    if (completed.isFile && completed.length() == chapter.sizeBytes) {
                        bytes += chapter.sizeBytes
                        continue
                    }
                    val part = File(staging, completed.name + ".part")
                    fetch(account, chapter.streamUrl, part) { amount ->
                        if (!enabled()) throw CancellationException("Audiobooks disabled")
                        if (currentAccount() != account) throw IOException("Audiobook account changed")
                        bytes += amount
                        val percent = ((bytes.toDouble() / total) * 100).toInt().coerceIn(0, 100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            current.update { it.copy(downloading = it.downloading + (book.id to percent / 100f)) }
                        }
                    }
                    if (part.length() != chapter.sizeBytes) throw IOException("Incomplete audiobook chapter")
                    java.nio.file.Files.move(part.toPath(), completed.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                book.coverUrl?.let { path ->
                    val cover = coverFile(staging, path)
                    try { fetch(account, path, cover) {} }
                    catch (_: IOException) { cover.delete() }
                }
                lock.withLock {
                    if (!enabled() || currentAccount() != account) return@withLock
                    val books = if (cache.books.any { it.id == book.id }) cache.books else cache.books + book
                    val installed = cache.copy(books = books, downloads = cache.downloads + (book.id to book.chapters.map { it.id }),
                        generations = cache.generations + (book.id to generation))
                    // Repairing a missing chapter changes availability without changing metadata.
                    if (installed == cache) publish() else persist(account, installed)
                    // Publish the catalog pointer before retiring older generations.
                    parent.listFiles()?.filter { it != staging && (it.name == base || it.name.startsWith("$base-")) }
                        ?.forEach { it.deleteRecursively() }
                }
            } catch (error: IOException) {
                Log.w("Caimack", "Could not download audiobook", error)
                if (currentAccount() == account) current.update { it.copy(failedDownloads = it.failedDownloads + book.id) }
            } finally {
                transfers.remove(key)
                withContext(kotlinx.coroutines.NonCancellable) { lock.withLock {
                    downloadJobs.remove(key)
                    if (currentAccount() == account) current.update { it.copy(downloading = it.downloading - book.id) }
                } }
            }
        }
    }

    fun removeDownload(id: String) {
        if (!enabled()) return
        val account = currentAccount() ?: return
        scope.launch {
            try {
                lock.withLock {
                    if (currentAccount() != account || (account to id) in downloadJobs) return@withLock
                    load(account)
                    persist(account, cache.copy(downloads = cache.downloads - id, generations = cache.generations - id))
                    val base = sha256(id)
                    accountDirectory(account).listFiles()?.filter { it.name == base || it.name.startsWith("$base-") }
                        ?.forEach { it.deleteRecursively() }
                }
            } catch (error: IOException) {
                Log.w("Caimack", "Could not remove audiobook download", error)
            }
        }
    }

    private suspend fun refresh(account: AudiobookAccount, full: Boolean) = refreshLock.withLock refresh@ {
        if (!enabled() || currentAccount() != account) return@refresh
        val pending = lock.withLock { load(account); cache }
        try {
            for ((id, progress) in pending.pendingProgress) {
                val winning = absentIfGone { timed(account) { api.progress(account.endpoint(id, "progress"), progress) } } ?: continue
                lock.withLock {
                    if (currentAccount() == account) {
                        val remaining = if (cache.pendingProgress[id] == progress) cache.pendingProgress - id else cache.pendingProgress
                        persist(account, cache.copy(pendingProgress = remaining,
                            books = cache.books.map { if (it.id == id) it.withLatestProgress(winning) else it }))
                    }
                }
            }
            for ((id, saved) in pending.pendingSaves) {
                absentIfGone {
                    if (saved) api.save(account.endpoint(id, "saved")) else api.unsave(account.endpoint(id, "saved"))
                } ?: continue
                lock.withLock {
                    if (currentAccount() == account && cache.pendingSaves[id] == saved) {
                        persist(account, cache.copy(pendingSaves = cache.pendingSaves - id,
                            books = cache.books.map { if (it.id == id) it.copy(saved = saved) else it }))
                    }
                }
            }
            if (!full) return@refresh
            val books = timed(account) { api.catalog(account.endpoint()) }
            lock.withLock {
                if (currentAccount() != account) return@withLock
                val freshIds = books.mapTo(hashSetOf()) { it.id }
                val known = cache.books.associateBy { it.id }
                val retained = cache.books.filter { it.id !in freshIds && it.id in cache.downloads }
                persist(account, cache.copy(books = books.map { it.withLatestProgress(known[it.id]?.progress) } + retained))
                lastCatalogRefresh = account to SystemClock.elapsedRealtime()
                current.update { it.copy(ready = true, online = true) }
            }
            for (book in books) {
                val path = book.coverUrl ?: continue
                if (book.id in state.value.downloaded) refreshCover(account, book.id, path)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (currentAccount() == account) current.update { it.copy(ready = true, online = false) }
        }
    }

    private fun coverFile(folder: File, path: String) = File(folder, "cover-" + sha256(path))

    private suspend fun refreshCover(account: AudiobookAccount, id: String, path: String) {
        val folder = bookDirectory(account, id)
        val target = coverFile(folder, path)
        if (target.isFile) return
        try {
            val temp = File.createTempFile("art-", ".part", accountDirectory(account))
            try {
                fetch(account, path, temp) {}
                lock.withLock {
                    if (currentAccount() != account || id !in cache.downloads || !folder.isDirectory ||
                        cache.books.none { it.id == id && it.coverUrl == path }) return
                    if (temp.renameTo(target)) {
                        folder.listFiles()?.filter { it != target && (it.name == "cover" || it.name.startsWith("cover-")) }
                            ?.forEach { it.delete() }
                        current.update { it.copy(artworkRevision = it.artworkRevision + 1) }
                    }
                }
            } finally { temp.delete() }
        } catch (_: IOException) {
            // Keep the previous offline artwork and retry on the next catalog refresh.
        }
    }

    private suspend fun <T> absentIfGone(request: suspend () -> T): T? {
        return try { request() } catch (error: HttpException) { if (error.code() == 404) null else throw error }
    }

    private suspend fun <T : Any> timed(account: AudiobookAccount, request: suspend () -> Response<T>): T {
        val start = SystemClock.elapsedRealtime()
        val response = request()
        if (!response.isSuccessful) throw HttpException(response)
        val roundTripMs = SystemClock.elapsedRealtime() - start
        val serverTime = response.headers()["X-Caimack-Server-Time-Ms"]?.toLongOrNull()
        if (serverTime != null && roundTripMs < 2_000 && currentAccount() == account) {
            val midpoint = System.currentTimeMillis() - roundTripMs / 2
            serverClock = account to (serverTime - midpoint)
        }
        return response.body() ?: throw IOException("Empty audiobook response")
    }

    private fun load(account: AudiobookAccount?) {
        if (loaded == account) return
        loaded = account
        metadata = account?.let { read<AudiobookCache>(cacheFile(it)) } ?: AudiobookCache()
        status = account?.let { read<AudiobookStatus>(statusFile(it)) }
        cache = status?.let { saved ->
            metadata.copy(
                books = metadata.books.map {
                    it.copy(progress = saved.progress[it.id], saved = it.id in saved.saved, savedAtMs = saved.savedAtMs[it.id])
                },
                pendingProgress = saved.pendingProgress, pendingSaves = saved.pendingSaves,
            )
        } ?: metadata
        current.value = AudiobookCatalog()
        publish()
    }

    private fun persist(account: AudiobookAccount, updated: AudiobookCache) {
        if (updated == cache) return
        val nextMetadata = AudiobookCache(updated.books.map { it.copy(progress = null, saved = false, savedAtMs = null) }, updated.downloads, updated.generations)
        val nextStatus = AudiobookStatus(
            updated.books.mapNotNull { book -> book.progress?.let { book.id to it } }.toMap(),
            updated.books.filter { it.saved }.mapTo(hashSetOf()) { it.id },
            updated.pendingProgress,
            updated.pendingSaves,
            updated.books.mapNotNull { book -> book.savedAtMs?.let { book.id to it } }.toMap(),
        )
        if (nextStatus != status) {
            statusFile(account).writeText(json.encodeToString(nextStatus))
            status = nextStatus
        }
        if (nextMetadata != metadata) {
            app.caimack.playback.replaceFile(cacheFile(account).baseFile) {
                it.write(json.encodeToString(nextMetadata).encodeToByteArray())
            }
            metadata = nextMetadata
        }
        cache = updated
        publish()
    }

    private fun publish() {
        val books = cache.books.map { book ->
            book.withLatestProgress(cache.pendingProgress[book.id]).copy(
                saved = cache.pendingSaves[book.id] ?: book.saved,
            )
        }
        val account = loaded
        val downloaded = books.filter { book ->
            account != null && cache.downloads[book.id] == book.chapters.map(AudiobookChapter::id) &&
                book.chapters.all { chapter ->
                    val file = chapterFile(bookDirectory(account, book.id), chapter)
                    file.isFile && file.length() == chapter.sizeBytes
                }
        }.mapTo(hashSetOf()) { it.id }
        current.update { it.copy(books = books, downloaded = downloaded) }
    }

    private suspend fun fetch(account: AudiobookAccount, path: String, file: File, onBytes: (Int) -> Unit) = kotlinx.coroutines.coroutineScope {
        val call = http.newCall(Request.Builder().url(remote(account, path)).build())
        val watcher = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { kotlinx.coroutines.awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Audiobook download failed with HTTP ${response.code}")
                response.body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                            onBytes(count)
                        }
                    }
                }
            }
        } finally { watcher.cancel() }
    }

    private fun accountDirectory(account: AudiobookAccount) = File(directory, sha256("${account.server}|${account.user}"))
    private fun cacheFile(account: AudiobookAccount) = AtomicFile(File(accountDirectory(account), "catalog.json"))
    private fun statusFile(account: AudiobookAccount) = AtomicFile(File(accountDirectory(account), "listening.json"))
    private fun bookDirectory(account: AudiobookAccount, id: String): File {
        val base = sha256(id)
        val generation = cache.generations[id]?.takeIf { loaded == account && it.matches(Regex("$base-[a-f0-9]{64}")) }
        return File(accountDirectory(account), generation ?: base)
    }
    private fun chapterFile(parent: File, chapter: AudiobookChapter) = File(parent, sha256(chapter.id))

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private inline fun <reified T> read(file: AtomicFile): T? =
        runCatching { json.decodeFromString<T>(file.readText()) }.getOrNull()

    private companion object {
        const val CATALOG_FRESH_MS = 30_000L
        const val PENDING_RETRY_MS = 30_000L
    }
}

internal fun Audiobook.withLatestProgress(candidate: AudiobookProgress?): Audiobook =
    if (candidate != null && candidate.updatedAtMs > (progress?.updatedAtMs ?: 0) && chapters.any { it.id == candidate.chapterId }) {
        copy(progress = candidate)
    } else this
