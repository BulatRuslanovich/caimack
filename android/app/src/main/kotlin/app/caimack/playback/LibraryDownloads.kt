// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 Bulat Ruslanovich

package app.caimack.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.scheduler.Requirements
import app.caimack.R
import app.caimack.api.Track
import app.caimack.sync.SYNC_RESERVE_BYTES
import app.caimack.sync.SpaceRequired
import app.caimack.sync.SyncHttpError
import app.caimack.sync.validateAudio
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
internal fun Cache.covered(key: String, length: Long): Boolean =
    length > 0 && isCached(key, 0, length) && getCachedSpans(key).all { it.file?.length() == it.length }

internal data class LibraryAudio(val track: Track, val url: HttpUrl, val version: String, val size: Long)

internal data class AudioPlan(
    val reused: Set<String>,
    val corrupt: Set<String>,
    val count: Int,
    val bytes: Long,
)

internal class RestartAudio : IOException("Restarting partial download")

/** Uses the standard Media3 cache and downloader, with a queue controlled by the sync job. */
@OptIn(UnstableApi::class)
internal class LibraryDownloads(
    private val context: Context,
    database: DatabaseProvider,
    private val cache: Cache,
    executor: Executor,
    private val json: Json,
    private val pinned: (String) -> Set<String> = { emptySet() },
) {
    private data class Connection(val client: OkHttpClient, val active: () -> Boolean)

    @Volatile private var connection: Connection? = null
    private val index = DefaultDownloadIndex(database, "Library")
    private val byTrack = ConcurrentHashMap<String, List<Offline>>()
    private val verified = ConcurrentHashMap<String, Long>()
    @Volatile private var failure: IOException? = null
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    init {
        index.getDownloads().use { cursor ->
            while (cursor.moveToNext()) {
                val download = cursor.download
                remember(download, download.state != Download.STATE_COMPLETED ||
                    cache.covered(download.request.customCacheKey ?: download.request.id, download.bytesDownloaded))
            }
        }
    }

    private val managerDelegate = lazy {
        val upstream = OkHttpDataSource.Factory { request ->
            val lan = connection?.takeIf { it.active() } ?: throw IOException("Library sync stopped")
            lan.client.newCall(request)
        }
        val cacheSources = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
        val downloaders = DefaultDownloaderFactory(cacheSources, executor)
        DownloadManager(context, index) { request ->
            object : Downloader {
                @Volatile private var downloader = downloaders.createDownloader(request)
                @Volatile private var canceled = false

                override fun download(progressListener: Downloader.ProgressListener?) {
                    if (canceled) throw InterruptedException()
                    try {
                        downloader.download(progressListener)
                    } catch (error: IOException) {
                        if (generateSequence<Throwable>(error) { it.cause }.none { it is RestartAudio }) throw error
                        if (canceled) throw InterruptedException()
                        downloader.remove()
                        downloader = downloaders.createDownloader(request)
                        downloader.download(progressListener)
                    }
                    if (canceled) throw InterruptedException()
                    try {
                        verify(cacheSources, request)
                    } catch (error: IOException) {
                        downloader.remove()
                        // After discarding the cache, a fresh writer must start at byte zero.
                        downloader = downloaders.createDownloader(request)
                        throw error
                    }
                }

                override fun cancel() {
                    canceled = true
                    downloader.cancel()
                }

                override fun remove() = downloader.remove()
            }
        }.apply {
            // The sync job supplies its own route and retry policy.
            minRetryCount = 1
            requirements = Requirements(0)
            maxParallelDownloads = 2
            addListener(object : DownloadManager.Listener {
                override fun onDownloadChanged(manager: DownloadManager, download: Download, error: Exception?) {
                    if (error != null) {
                        val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SyncHttpError>().firstOrNull()
                        if (cause != null) failure = cause
                    }
                    remember(download)
                    changes.value++
                }

                override fun onDownloadRemoved(manager: DownloadManager, download: Download) {
                    val id = trackId(download.request)
                    byTrack.computeIfPresent(id) { _, entries ->
                        entries.filterNot { it.download.request.id == download.request.id }.takeIf { it.isNotEmpty() }
                    }
                    changes.value++
                }
            })
        }
    }
    private val manager by managerDelegate

    fun release() {
        if (managerDelegate.isInitialized()) manager.release()
    }

    private fun trackId(request: DownloadRequest) = request.id.substringAfter(':').substringBeforeLast(':')

    private fun verify(
        sources: CacheDataSource.Factory,
        request: DownloadRequest,
        expected: String = request.id.substringAfterLast(':'),
    ) {
        val source = sources.createDataSourceForRemovingDownload()
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            source.open(DataSpec.Builder().setUri(request.uri).setKey(request.customCacheKey).build())
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val count = source.read(buffer, 0, buffer.size)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        } finally {
            source.close()
        }
        val actual = digest.digest().toHexString()
        if (actual != expected) throw IOException("Downloaded audio checksum mismatch")
    }

    private fun remember(download: Download, intact: Boolean = true) {
        val track = runCatching { json.decodeFromString<Track>(download.request.data.decodeToString()) }.getOrNull() ?: return
        val entry = Offline(download, track, intact)
        byTrack.compute(track.id) { _, entries ->
            entries.orEmpty().filterNot { it.download.request.id == download.request.id } + entry
        }
    }

    private fun Offline.belongsTo(owner: String) = download.request.id.startsWith("$owner:")

    fun entries(owner: String): List<Offline> = byTrack.values.flatten().filter { it.belongsTo(owner) }

    private fun List<Offline>.latest(owner: String) = asSequence()
        .filter { it.done && it.belongsTo(owner) }.maxByOrNull { it.download.updateTimeMs }

    fun completed(owner: String, trackId: String): Offline? = byTrack[trackId]?.latest(owner)

    fun collectCompleted(owner: String, ready: MutableMap<String, Offline>) {
        for ((id, versions) in byTrack) versions.latest(owner)?.let { ready[id] = it }
    }

    fun archivedBytes(owners: Set<String>): Long = byTrack.values.sumOf { entries ->
        entries.filter { it.download.request.id.substringBefore(':') in owners }
            .sumOf { it.download.bytesDownloaded.coerceAtLeast(0) }
    }

    fun clearArchives(owners: Set<String>, current: () -> String?) {
        for (owner in owners) {
            if (owner == current()) continue
            entries(owner).forEach {
                val request = it.download.request
                if (request.customCacheKey == "library:${request.id}" && owner != current() && trackId(request) !in pinned(owner))
                    manager.removeDownload(request.id)
            }
        }
    }

    fun remove(owner: String, trackIds: Collection<String>) {
        trackIds.forEach { trackId ->
            byTrack[trackId].orEmpty().filter { it.belongsTo(owner) }.forEach { manager.removeDownload(it.download.request.id) }
        }
    }

    suspend fun plan(
        owner: String,
        files: List<LibraryAudio>,
        repair: Boolean,
        selected: (String) -> Offline?,
        active: () -> Boolean,
    ): AudioPlan = withContext(Dispatchers.IO) {
        val reused = mutableSetOf<String>()
        val corrupt = mutableSetOf<String>()
        val sources = CacheDataSource.Factory().setCache(cache)
        var count = 0
        var bytes = 0L
        for (file in files) {
            currentCoroutineContext().ensureActive()
            if (!active()) throw CancellationException("Library sync stopped")
            val key = "$owner:${file.track.id}:${file.version}"
            val present = byTrack[file.track.id]?.find {
                it.download.request.id == key && it.download.state == Download.STATE_COMPLETED
            }
            if (present != null) {
                if (cache.covered("library:$key", file.size)) {
                    if (!repair && present.intact) continue
                    try {
                        verify(sources, present.download.request)
                        if (!present.intact) {
                            remember(present.download)
                            changes.value++
                        }
                        continue
                    } catch (_: IOException) {
                        // Defer discarding corrupt spans until the user accepts the transfer.
                        corrupt.add(key)
                    }
                }
                if (present.intact) {
                    remember(present.download, intact = false)
                    changes.value++
                }
            }
            val other = selected(file.track.id)
            if (other != null && other.done && other.track?.mediaVersion == file.version &&
                other.download.bytesDownloaded == file.size && other.download.request.mimeType == null
            ) {
                val request = other.download.request
                val cacheKey = request.customCacheKey
                if (cacheKey != null && cache.covered(cacheKey, file.size) &&
                    (!repair && verified[key] == other.download.updateTimeMs ||
                        runCatching { verify(sources, request, file.version) }.isSuccess)
                ) {
                    verified[key] = other.download.updateTimeMs
                    reused.add(file.track.id)
                    continue
                }
            }
            ++count
            val cached = if (key in corrupt) 0L else cache.getCachedBytes("library:$key", 0, file.size)
            bytes = Math.addExact(bytes, file.size - cached)
        }
        AudioPlan(reused, corrupt, count, bytes)
    }

    suspend fun sync(
        reserve: (Long) -> Unit,
        owner: String,
        files: List<LibraryAudio>,
        client: OkHttpClient,
        plan: AudioPlan,
        prune: Boolean,
        active: () -> Boolean,
        progress: (completed: Int, bytes: Long, totalBytes: Long) -> Unit,
    ) {
        val wanted = files.filterNot { it.track.id in plan.reused }.associateBy { "$owner:${it.track.id}:${it.version}" }
        for (key in plan.corrupt) {
            if (!active()) throw CancellationException("Library sync stopped")
            if (key in wanted) cache.removeResource("library:$key")
        }
        val manifest = files.associateBy { it.url }
        val guarded = client.newBuilder().addInterceptor { chain ->
            failure?.let { throw it }
            val request = chain.request()
            val file = manifest[request.url] ?: throw IOException("Unlisted audio")
            val response = chain.proceed(request)
            try {
                validateAudio(response, file)
                response
            } catch (error: IOException) {
                response.close()
                if (error is SyncHttpError) failure = error
                throw error
            }
        }.build()
        val trackIds = files.mapTo(hashSetOf()) { it.track.id }
        val totalBytes = files.sumOf { it.size }
        withContext(Dispatchers.Main) {
            if (!active()) throw CancellationException("Library sync stopped")
            val manager = manager
            awaitIdle(manager)
            // A process may have stopped with queued work for another account or an older snapshot.
            manager.currentDownloads.filter { it.stopReason == Download.STOP_REASON_NONE }
                .forEach { manager.setStopReason(it.request.id, WAITING_FOR_SYNC) }

            val previous = entries(owner).groupBy { it.track!!.id }
            fun removeOtherVersions(trackId: String, keep: String) {
                previous[trackId].orEmpty().filter { it.download.request.id != keep }
                    .forEach { manager.removeDownload(it.download.request.id) }
            }
            fun entry(id: String, file: LibraryAudio) = byTrack[file.track.id].orEmpty()
                .firstOrNull { it.download.request.id == id }

            if (prune && active()) {
                val protected = pinned(owner)
                previous.filterKeys { it !in trackIds && it !in protected }.values.flatten()
                    .forEach { manager.removeDownload(it.download.request.id) }
            }

            var completed = plan.reused.size
            var bytes = files.sumOf { if (it.track.id in plan.reused) it.size else 0L }
            val pending = wanted.filter { (id, file) ->
                if (entry(id, file)?.done == true) {
                    completed++
                    bytes += file.size
                    if (prune) removeOtherVersions(file.track.id, id)
                    false
                } else {
                    // Keep the last complete version playable while replacing it.
                    if (prune) previous[file.track.id].orEmpty().filter { !it.done && it.download.request.id != id }
                        .forEach { manager.removeDownload(it.download.request.id) }
                    true
                }
            }
            progress(completed, bytes, totalBytes)

            var failed = 0
            failure = null
            connection = Connection(guarded, active)
            try {
                for (batch in pending.entries.chunked(BATCH_SIZE)) {
                    if (!active()) throw CancellationException("Library sync stopped")
                    fun remainingBytes() = batch.sumOf { (id, file) ->
                        (file.size - cache.getCachedBytes("library:$id", 0, file.size)).coerceAtLeast(0)
                    }
                    val required = Math.addExact(remainingBytes(), SYNC_RESERVE_BYTES)
                    reserve(required)
                    if (withContext(Dispatchers.IO) { context.filesDir.usableSpace } < required)
                        throw SpaceRequired()
                    val previousFailures = failed
                    if (!active()) throw CancellationException("Library sync stopped")
                    batch.forEach { (id, file) ->
                        manager.addDownload(
                            DownloadRequest.Builder(id, file.url.toString().toUri())
                                .setCustomCacheKey("library:$id")
                                .setData(json.encodeToString(file.track).encodeToByteArray())
                                .build(),
                        )
                    }
                    manager.resumeDownloads()
                    while (withTimeoutOrNull(500) { awaitIdle(manager); true } != true) {
                        if (!active()) throw CancellationException("Library sync stopped")
                        val finished = batch.count { (id, file) -> entry(id, file)?.done == true }
                        val transferred = batch.sumOf { (id, file) ->
                            entry(id, file)?.download?.bytesDownloaded?.coerceIn(0L, file.size) ?: 0L
                        }
                        progress(completed + finished, bytes + transferred, totalBytes)
                    }
                    if (!active()) throw CancellationException("Library sync stopped")
                    batch.forEach { (id, file) ->
                        if (entry(id, file)?.done == true) {
                            completed++
                            bytes += file.size
                            removeOtherVersions(file.track.id, id)
                        } else failed++
                    }
                    progress(completed, bytes, totalBytes)
                    failure?.let { throw it }
                    // Space already consumed by successful files is no longer needed for a retry.
                    if (failed > previousFailures && withContext(Dispatchers.IO) {
                            context.filesDir.usableSpace - SYNC_RESERVE_BYTES < remainingBytes()
                        }) throw SpaceRequired()
                }
                reserve(0)
                awaitIdle(manager)
            } finally {
                manager.pauseDownloads()
                connection = null
                // Pause is asynchronous. Let the writer commit the final span before
                // another pass or a reopened cache observes its length.
                withContext(NonCancellable) { awaitIdle(manager) }
            }
            if (failed > 0) throw IOException(context.getString(R.string.sync_audio_failed, failed))
        }
    }

    private companion object {
        const val BATCH_SIZE = 24
        const val WAITING_FOR_SYNC = 1
    }
}
