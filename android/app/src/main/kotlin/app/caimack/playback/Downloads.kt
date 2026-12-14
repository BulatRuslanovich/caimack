// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import app.caimack.api.Track
import app.caimack.api.UserSettings
import app.caimack.api.audioUrl
import app.caimack.session.Server
import app.caimack.storage.sha256
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
data class Offline(val download: Download, val track: Track?, val intact: Boolean = true) {
    val done: Boolean get() = intact && download.state == Download.STATE_COMPLETED
    val pending: Boolean get() = when (download.state) {
        Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_STOPPED, Download.STATE_RESTARTING -> true
        else -> false
    }
    val percent: Float get() = download.percentDownloaded.coerceIn(0f, 100f)
}

@OptIn(UnstableApi::class)
class Downloads(
    private val context: Context,
    private val http: OkHttpClient,
    private val server: Server,
    private val json: Json,
    private val libraryOwner: () -> String?,
    private val account: () -> String? = libraryOwner,
    deferLoad: Boolean = false,
    private val canDownload: () -> Boolean,
) {
    private val database = StandaloneDatabaseProvider(context)
    private val cache = SimpleCache(File(context.filesDir, "downloads"), NoOpCacheEvictor(), database)
    private val upstream = OkHttpDataSource.Factory(http)
    private val executor = Executors.newFixedThreadPool(2)
    private val libraryDelegate = lazy { LibraryDownloads(context, database, cache, executor, json) }
    internal val library by libraryDelegate
    private val current = MutableStateFlow<Map<String, Offline>>(emptyMap())

    val state: StateFlow<Map<String, Offline>> = current

    private val indexed = java.util.concurrent.ConcurrentHashMap<String, Offline>()
    @Volatile private var lastAccount: String? = null
    @Volatile private var prefix: String? = null

    @Synchronized private fun owner(): String? {
        val key = account()
        if (key != lastAccount) {
            prefix = key?.let { sha256(it) + ":" }
            lastAccount = key
        }
        return prefix
    }

    // Keep requests scoped to their Media3 account IDs until the service acknowledges them.
    private class Submission(var sent: Boolean = false, var cancelled: Boolean = false)
    private val submissions = java.util.concurrent.ConcurrentHashMap<String, Submission>()
    private val preparingIds = MutableStateFlow<Set<String>>(emptySet())
    internal val preparing: StateFlow<Set<String>> = preparingIds

    @Synchronized private fun publishPreparing() {
        val prefix = owner()?.plus("manual:")
        preparingIds.value = submissions.keys.mapNotNullTo(mutableSetOf()) {
            if (prefix != null && it.startsWith(prefix)) it.removePrefix(prefix) else null
        }
    }

    fun refreshOwner() {
        publishPreparing()
        current.value = indexed.values.filter(::visible).sortedBy { it.download.request.id.contains(":manual:") }
            .associateBy { it.track!!.id }
    }

    private fun sources(id: String) = CacheDataSource.Factory().setCache(cache)
        .setCacheKeyFactory { spec -> spec.key ?: "$id|${spec.uri}" }

    fun offlineSources(id: String) = sources(id).setCacheWriteDataSinkFactory(null)

    val manager = DownloadManager(context, DefaultDownloadIndex(database)) { request ->
        val network = OkHttpDataSource.Factory { call ->
            if (owner()?.let { request.id.startsWith(it) } != true) throw java.io.IOException("Download account changed")
            http.newCall(call)
        }
        DefaultDownloaderFactory(sources(request.id).setUpstreamDataSourceFactory(network), executor)
            .createDownloader(request)
    }.apply {
        maxParallelDownloads = 2
        addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
                val entry = offlineOf(download)
                indexed[download.request.id] = entry
                val id = download.request.id
                if (submissions[id]?.sent == true) {
                    val request = submissions.remove(id)
                    publishPreparing()
                    if (request?.cancelled == true && entry.pending) downloadManager.removeDownload(id)
                }
                if (visible(entry)) current.value = current.value + (entry.track!!.id to entry)
            }

            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                indexed.remove(download.request.id)
                refreshOwner()
            }
        })
    }

    val playback: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(context,upstream))
        .setCacheWriteDataSinkFactory(null)

    init { if (!deferLoad) initialize() }

    internal fun initialize() {
        val all = mutableMapOf<String, Offline>()
        manager.downloadIndex.getDownloads().use { cursor ->
            val segments = cache.keys.filter { '|' in it }.groupBy { it.substringBefore('|') }
            while (cursor.moveToNext()) {
                val download = cursor.download
                val id = download.request.id
                val entry = offlineOf(download)
                val intact = when {
                    !entry.done -> true
                    download.request.mimeType == MimeTypes.APPLICATION_M3U8 -> {
                        val keys = segments[id].orEmpty()
                        keys.isNotEmpty() && keys.all { key ->
                            val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(key))
                            cache.covered(key, length)
                        } && keys.sumOf { cache.getCachedBytes(it, 0, Long.MAX_VALUE) } >= download.bytesDownloaded
                    }
                    else -> cache.covered(download.request.customCacheKey ?: id, download.bytesDownloaded)
                }
                all[id] = entry.copy(intact = intact)
            }
        }
        all.forEach { (id, value) -> indexed.putIfAbsent(id, value) }
        library // Hydrate the independent LAN index on the same IO worker.
        refreshOwner()
    }

    fun visible(entry: Offline): Boolean = entry.track != null &&
        owner()?.let { entry.download.request.id.startsWith(it) } == true

    fun automaticIds(): Set<String> = indexed.values.filter { visible(it) && it.download.request.id.startsWith("${owner()}auto:") }
        .mapNotNullTo(hashSetOf()) { it.track?.id }

    internal fun libraryEntries(): List<Offline> = libraryOwner()?.let(library::entries).orEmpty()

    fun entry(trackId: String, manual: Map<String, Offline> = current.value): Offline? =
        libraryOwner()?.let { library.completed(it, trackId) } ?: manual[trackId]?.takeIf(::visible)

    fun completed(trackId: String): Download? = entry(trackId)?.takeIf { it.done }?.download

    fun tracks(): List<Track> = (libraryEntries() + current.value.values.filter(::visible))
        .filter { it.done }.mapNotNull { it.track }.distinctBy { it.id }.sortedBy { it.title.lowercase() }

    suspend fun add(
        tracks: List<Track>, settings: UserSettings, active: () -> Boolean,
        beforeDownload: suspend () -> Unit = {},
    ) = withContext(Dispatchers.Main.immediate) {
        val prefix = owner()?.plus("manual:") ?: return@withContext
        if (!active()) return@withContext
        val batch = missing(tracks).associateBy { prefix + it.id }.filterKeys { !submissions.containsKey(it) }
        if (batch.isEmpty()) return@withContext
        val requests = batch.mapValues { Submission() }
        submissions.putAll(requests)
        publishPreparing()
        try {
            withContext(Dispatchers.IO) { beforeDownload() }
            for ((id, track) in batch) {
                val submission = requests.getValue(id)
                if (submission.cancelled) continue
                if (!active() || !canDownload() || prefix != owner()?.plus("manual:")) break
                val request = request(track, settings, prefix)
                if (submission.cancelled || completed(track.id) != null) continue
                if (!active() || !canDownload() || prefix != owner()?.plus("manual:")) break
                DownloadService.sendAddDownload(context, OfflineService::class.java, request, false)
                submission.sent = true
                kotlinx.coroutines.yield()
            }
        } finally {
            requests.forEach { (id, request) -> if (!request.sent) submissions.remove(id, request) }
            publishPreparing()
        }
    }

    @androidx.annotation.MainThread
    fun cancelPending(trackIds: Collection<String>) {
        val prefix = owner()?.plus("manual:") ?: return
        trackIds.forEach { trackId ->
            val id = prefix + trackId
            submissions[id]?.let {
                it.cancelled = true
                if (!it.sent) submissions.remove(id)
            }
            if (indexed[id]?.pending == true) manager.removeDownload(id)
        }
        publishPreparing()
    }

    suspend fun addInBackground(tracks: List<Track>, settings: UserSettings, active: () -> Boolean = { true }): List<String> {
        withContext(Dispatchers.Main) { if (active() && canDownload()) manager.resumeDownloads() }
        val added = mutableListOf<String>()
        val prefix = owner() ?: return added
        for (track in missing(tracks)) {
            if (!active()) break
            val request = request(track, settings, prefix + "auto:")
            withContext(Dispatchers.Main) {
                if (prefix == owner() && active() && canDownload()) {
                    manager.addDownload(request)
                    added += track.id
                }
            }
            if (!canDownload()) break
        }
        return added
    }

    fun removeInBackground(trackIds: Collection<String>): List<String> {
        val owned = trackIds.intersect(automaticIds()).toList()
        owned.forEach { manager.removeDownload("${owner()}auto:$it") }
        return owned
    }

    suspend fun awaitIdle() = withContext(Dispatchers.Main) { awaitIdle(manager) }

    private fun missing(tracks: List<Track>) =
        if (!canDownload()) emptyList()
        else tracks.filter { entry(it.id)?.takeIf { e -> e.intact }?.download?.state.let { state -> state == null || state == Download.STATE_FAILED } }

    private suspend fun request(track: Track, settings: UserSettings, prefix: String): DownloadRequest {
        val (uri, mime) = sourceOf(track, settings)
        val id = prefix + track.id
        return DownloadRequest.Builder(id, uri.toUri())
            .setCustomCacheKey(if (mime == null) id else null)
            .setMimeType(mime)
            .setData(json.encodeToString(Track.serializer(), track).toByteArray())
            .build()
    }

    fun remove(trackIds: Collection<String>) {
        if (canDownload()) libraryOwner()?.let { library.remove(it, trackIds) }
        indexed.values.filter { visible(it) && it.track?.id in trackIds }.forEach {
            DownloadService.sendRemoveDownload(context, OfflineService::class.java, it.download.request.id, false)
        }
    }

    internal fun release() {
        if (libraryDelegate.isInitialized()) library.release()
        manager.release()
        executor.shutdownNow()
        cache.release()
        database.close()
    }

    private suspend fun sourceOf(track: Track, settings: UserSettings): Pair<String, String?> {
        val original = server.audioUrl(track.id, track.mediaVersion).toString() to null
        if (settings.quality == "Original") return original

        val master = server.audioUrl(track.id, track.mediaVersion, settings.quality) ?: return original

        val variant = http.hlsMaster(master)?.lines()
            ?.zipWithNext()
            ?.filter { (info, _) -> info.startsWith("#EXT-X-STREAM-INF") }
            ?.maxByOrNull { (info, _) -> BANDWIDTH.find(info)?.groupValues?.get(1)?.toLong() ?: 0 }
            ?.let { (_, path) -> master.resolve(path) }
        return variant?.let { it.toString() to MimeTypes.APPLICATION_M3U8 } ?: original
    }

    private fun offlineOf(download: Download) = Offline(
        download,
        runCatching { json.decodeFromString(Track.serializer(), String(download.request.data)) }.getOrNull(),
    )

    private companion object {
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")
    }
}

@OptIn(UnstableApi::class)
internal suspend fun awaitIdle(manager: DownloadManager) {
    if (manager.isIdle) return
    suspendCancellableCoroutine { continuation ->
        val listener = object : DownloadManager.Listener {
            override fun onIdle(downloadManager: DownloadManager) {
                downloadManager.removeListener(this)
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
        manager.addListener(listener)
        continuation.invokeOnCancellation { manager.removeListener(listener) }
    }
}
