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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
data class Offline(val download: Download, val track: Track?, val intact: Boolean = true) {
    val requestId: String get() = download.request.id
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
    private val prepareMode: suspend () -> Unit = {},
    private val canDownload: () -> Boolean,
) {
    private val reasons = context.getSharedPreferences("download-reasons", Context.MODE_PRIVATE)
    private val queue = Mutex()
    @Volatile private var suspended = deferLoad
    private fun allowed() = !suspended && canDownload()

    private suspend fun queueOwner(): String? {
        val prefix = owner() ?: return null
        if (!canDownload()) return null
        // Login publishes the session before the download-mode collector necessarily runs.
        // Wait for the owner's index and recheck the binding after the suspension.
        prepareMode()
        return prefix.takeIf { it == owner() && allowed() }
    }

    private fun scopeKey(): String? = account()?.let {
        if ('|' in it) sha256(it.substringBeforeLast('|') + "\n" + it.substringAfterLast('|')) else it
    }
    private fun ids(key: String) = reasons.getStringSet(key, emptySet()).orEmpty()
    internal fun pinned(owner: String) = ids("manual:$owner")
    private fun retained(owner: String) = ids("retained:$owner")
    internal fun retainOriginals(owner: String, tracks: Set<String>) {
        if (tracks.isNotEmpty() && owner == scopeKey())
            reasons.edit().putStringSet("retained:$owner", retained(owner) + tracks).apply()
    }
    internal fun selected(trackId: String): Offline? = owner()?.let { selected(it, trackId) }

    private fun selected(prefix: String, trackId: String): Offline? {
        val manual = indexed[prefix + "manual:" + trackId]
        val automatic = indexed[prefix + "auto:" + trackId]
        return if (manual?.done != true && automatic?.done == true) automatic else manual ?: automatic
    }

    val favoriteRevision = MutableStateFlow(0L)
    internal fun favoriteIds(): Set<String>? = scopeKey()?.let { reasons.getStringSet("favorites:$it", null) }
    @Synchronized internal fun rememberLike(id: String, liked: Boolean) {
        val key = scopeKey() ?: return
        // Before the first complete selection the regular page cache is authoritative.
        val before = reasons.getStringSet("favorites:$key", null) ?: return
        reasons.edit().putStringSet("favorites:$key", if (liked) before + id else before - id).apply()
        favoriteRevision.update { it + 1 }
    }
    @Synchronized internal fun rememberFavorites(owner: String, ids: Set<String>) {
        val key = scopeKey() ?: return
        if (owner != account() || reasons.getStringSet("favorites:$key", null) == ids) return
        reasons.edit().putStringSet("favorites:$key", ids).apply()
        favoriteRevision.update { it + 1 }
    }
    val removed = MutableStateFlow(0L)

    private val database = StandaloneDatabaseProvider(context)
    private val cache = SimpleCache(File(context.filesDir, "downloads"), NoOpCacheEvictor(), database)
    private val upstream = OkHttpDataSource.Factory(http)
    private val executor = Executors.newFixedThreadPool(2)
    private val libraryDelegate = lazy { LibraryDownloads(context, database, cache, executor, json, ::pinned) }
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
    private class Submission(@Volatile var sent: Boolean = false, @Volatile var cancelled: Boolean = false) {
        @Volatile var acknowledged = false
    }
    private val submissions = java.util.concurrent.ConcurrentHashMap<String, Submission>()
    private val preparingIds = MutableStateFlow<Set<String>>(emptySet())
    internal val preparing: StateFlow<Set<String>> = preparingIds

    @Synchronized private fun publishPreparing() {
        val prefix = owner()?.plus("manual:")
        preparingIds.value = submissions.keys.mapNotNullTo(mutableSetOf()) {
            if (prefix != null && it.startsWith(prefix)) it.removePrefix(prefix) else null
        }
    }

    // Media3 emits several transitions per file. Keep individual lookups current
    // while publishing a single immutable UI snapshot for each burst.
    private val main = android.os.Handler(context.mainLooper)
    private var publicationPending = false

    @androidx.annotation.MainThread
    private fun schedulePublication() {
        if (publicationPending) return
        publicationPending = true
        main.postDelayed({
            publicationPending = false
            refreshOwner()
        }, 80)
    }

    fun refreshOwner() {
        publishPreparing()
        current.value = indexedEntries()
    }

    private fun indexedEntries(): Map<String, Offline> {
        val prefix = owner()
        val entries = mutableMapOf<String, Offline>()
        if (prefix != null) for ((key, entry) in indexed) {
            val id = entry.track?.id ?: continue
            if (key.startsWith(prefix) && id !in entries) selected(prefix, id)?.let { entries[id] = it }
        }
        return entries
    }

    private fun sources(id: String) = CacheDataSource.Factory().setCache(cache)
        .setCacheKeyFactory { spec -> spec.key ?: "$id|${spec.uri}" }

    fun offlineSources(id: String) = sources(id).setCacheWriteDataSinkFactory(null)

    val manager = DownloadManager(context, DefaultDownloadIndex(database)) { request ->
        val network = OkHttpDataSource.Factory { call ->
            if (!allowed() || owner()?.let { request.id.startsWith(it) } != true) throw java.io.IOException("Download account changed")
            if (request.id.contains(":auto:") && context.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered)
                throw java.io.IOException("Waiting for unmetered network")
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
                    request?.acknowledged = true
                    if (request?.cancelled == true && entry.pending) downloadManager.removeDownload(id)
                }
                if (visible(entry)) {
                    schedulePublication()
                    if (!allowed() && entry.pending && download.stopReason == Download.STOP_REASON_NONE)
                        downloadManager.setStopReason(id, WAIT_FOR_SELECTION)
                }
            }

            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                indexed.remove(download.request.id)
                schedulePublication()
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

    // Look up each completed version by the same rule used by the renderer. The
    // old copy stays playable until its replacement has actually completed.
    internal fun available(manual: Map<String, Offline> = indexedEntries()): Map<String, Offline> {
        val ready = mutableMapOf<String, Offline>()
        libraryOwner()?.let { owner -> library.collectCompleted(owner, ready) }
        val prefix = owner() ?: return emptyMap()
        manual.forEach { (id, entry) ->
            if (entry.done && entry.download.request.id.startsWith(prefix)) ready.putIfAbsent(id, entry)
        }
        return ready
    }

    internal fun originalIds(available: Map<String, Offline>): Set<String> {
        val owner = libraryOwner() ?: return emptySet()
        val reused = retained(owner)
        val prefix = "$owner:"
        return available.mapNotNullTo(hashSetOf()) { (id, entry) ->
            val request = entry.download.request
            id.takeIf { request.id.startsWith(prefix) || (id in reused && request.mimeType == null) }
        }
    }

    fun entry(trackId: String, manual: Map<String, Offline> = current.value): Offline? =
        libraryOwner()?.let { library.completed(it, trackId) } ?:
            if (manual === current.value) selected(trackId) else manual[trackId]?.takeIf(::visible)

    fun completed(trackId: String): Download? = entry(trackId)?.takeIf { it.done }?.download

    internal class ManualBatch {
        var owner: String? = null
        var prefix: String? = null
        var pins = emptySet<String>()
        val created = hashSetOf<String>()
        val failed = hashSetOf<String>()
    }

    private fun queued(track: String, prefix: String) = submissions.containsKey(prefix + "manual:" + track) ||
        submissions.containsKey(prefix + "auto:" + track)

    // A stopped Media3 request retains its cache key. Discard only superseded
    // partial automatic transfers before using the same key for the new version.
    private suspend fun reconcileStopped(tracks: List<Track>, prefix: String, valid: () -> Boolean) {
        val wanted = tracks.associateBy { it.id }
        val stale = withContext(Dispatchers.Main.immediate) {
            val removing = mutableSetOf<String>()
            for (download in manager.currentDownloads) {
                if (!valid()) break
                val id = download.request.id
                if (!id.startsWith(prefix + "auto:") || download.stopReason != WAIT_FOR_SELECTION) continue
                val track = wanted[id.substringAfterLast(':')] ?: continue
                if (completed(track.id) != null || indexed[id]?.track?.mediaVersion == track.mediaVersion) continue
                removing += id
                manager.removeDownload(id)
            }
            removing
        }
        if (stale.isEmpty()) return
        withTimeoutOrNull(30_000) {
            while (valid() && stale.any { indexed.containsKey(it) }) delay(25)
        } ?: throw java.io.IOException("Timed out replacing a stopped download")
    }

    suspend fun add(
        tracks: List<Track>, settings: UserSettings, active: () -> Boolean,
        beforeDownload: suspend () -> Unit = {},
    ) = addManual(tracks, settings, active, null, beforeDownload)

    internal suspend fun addManual(
        tracks: List<Track>, settings: UserSettings, active: () -> Boolean,
        command: ManualBatch?, beforeDownload: suspend () -> Unit = {},
    ) = queue.withLock {
        val accountPrefix = queueOwner() ?: return@withLock
        val ownerKey = scopeKey() ?: return@withLock
        val prefix = accountPrefix + "manual:"
        val job = currentCoroutineContext()[Job]
        fun valid() = job?.isActive == true && active() && allowed() && accountPrefix == owner()
        if (!valid()) return@withLock
        reconcileStopped(tracks, accountPrefix, ::valid)
        if (!valid()) return@withLock
        val batch = withContext(Dispatchers.IO) {
            missing(tracks).filterNot { queued(it.id, accountPrefix) }.associateBy { prefix + it.id }
        }
        val requests = batch.mapValues { Submission() }
        val ids = tracks.mapTo(hashSetOf()) { it.id }
        try {
            withContext(Dispatchers.Main.immediate) {
                if (!valid()) return@withContext
                val existing = pinned(ownerKey)
                command?.apply {
                    this.owner = ownerKey
                    this.prefix = accountPrefix
                    pins = ids - existing
                }
                reasons.edit().putStringSet("manual:$ownerKey", existing + ids).apply()
                submissions.putAll(requests)
                publishPreparing()
                // Explicitly selected, already queued automatic transfers keep
                // their cache keys and still require an unmetered connection.
                manager.currentDownloads.filter {
                    it.stopReason == WAIT_FOR_SELECTION && it.request.id.startsWith(accountPrefix) &&
                        it.request.id.substringAfterLast(':') in ids && completed(it.request.id.substringAfterLast(':')) == null
                }.forEach { manager.setStopReason(it.request.id, Download.STOP_REASON_NONE) }
            }
            if (!valid() || batch.isEmpty()) return@withLock
            withContext(Dispatchers.IO) { beforeDownload() }
            val window = ArrayDeque<Submission>()
            for ((id, track) in batch) {
                while (window.size >= 24) {
                    if (!valid()) return@withLock
                    if (window.first().acknowledged) window.removeFirst() else delay(25)
                }
                val submission = requests.getValue(id)
                if (!valid()) break
                if (submission.cancelled || completed(track.id) != null) continue
                try {
                    val request = withContext(Dispatchers.IO) { request(track, settings, prefix) }
                    withContext(Dispatchers.Main.immediate) {
                        if (!valid() || submission.cancelled || entry(track.id)?.let { it.pending || it.done } == true)
                            return@withContext
                        DownloadService.sendAddDownload(context, OfflineService::class.java, request, false)
                        submission.sent = true
                        window.addLast(submission)
                        command?.created?.add(track.id)
                    }
                } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                catch (error: Exception) {
                    if (command == null) throw error
                    command.failed.add(track.id)
                }
                yield()
            }
        } finally {
            requests.forEach { (id, request) -> if (!request.sent) submissions.remove(id, request) }
            publishPreparing()
        }
    }

    @androidx.annotation.MainThread
    internal fun cancel(command: ManualBatch) {
        val ownerKey = command.owner ?: return
        val prefix = command.prefix ?: return
        fun ready(id: String) = indexed[prefix + "manual:" + id]?.done == true ||
            indexed[prefix + "auto:" + id]?.done == true || library.completed(ownerKey, id) != null
        val unpin = command.pins.filterNot(::ready).toSet()
        reasons.edit().putStringSet("manual:$ownerKey", pinned(ownerKey) - unpin).apply()
        command.created.filterNot(::ready).forEach { trackId ->
            val id = prefix + "manual:" + trackId
            submissions[id]?.cancelled = true
            if (indexed[id]?.pending == true) manager.removeDownload(id)
        }
    }

    internal fun pending(trackId: String) = owner()?.let { queued(trackId, it) } == true || entry(trackId)?.pending == true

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

    suspend fun addInBackground(tracks: List<Track>, settings: UserSettings, active: () -> Boolean = { true }): List<String> = queue.withLock {
        val added = mutableListOf<String>()
        val prefix = queueOwner() ?: return@withLock added
        fun valid() = prefix == owner() && active() && allowed()
        if (!valid()) return@withLock added
        reconcileStopped(tracks, prefix, ::valid)
        withContext(Dispatchers.Main) {
            if (!valid()) return@withContext
            val wanted = tracks.associateBy { it.id }
            for (download in manager.currentDownloads) {
                val id = download.request.id
                if (!id.startsWith(prefix + "auto:") || download.stopReason != WAIT_FOR_SELECTION) continue
                val track = wanted[id.substringAfterLast(':')] ?: continue
                if (completed(track.id) == null && indexed[id]?.track?.mediaVersion == track.mediaVersion)
                    manager.setStopReason(id, Download.STOP_REASON_NONE)
            }
            manager.resumeDownloads()
        }
        for (track in missing(tracks)) {
            currentCoroutineContext().ensureActive()
            if (!valid()) break
            if (queued(track.id, prefix)) continue
            val request = request(track, settings, prefix + "auto:")
            withContext(Dispatchers.Main) {
                if (valid() && !queued(track.id, prefix) && entry(track.id)?.let { it.done || it.pending } != true) {
                    submissions[request.id] = Submission(sent = true)
                    try {
                        manager.addDownload(request)
                        added += track.id
                    } catch (error: Exception) {
                        submissions.remove(request.id)
                        throw error
                    }
                }
            }
        }
        added
    }

    suspend fun pruneAutomatic(wanted: Set<String>, active: () -> Boolean): Unit = queue.withLock {
        val key = scopeKey() ?: return
        if (!active() || !allowed()) return
        val stale = obsoleteAutomatic(automaticIds(), wanted, pinned(key), retained(key))
        for (track in stale) {
            if (!active() || !allowed() || key != scopeKey()) return
            if (track !in pinned(key)) manager.removeDownload("${owner()}auto:$track")
        }
    }

    fun removeInBackground(trackIds: Collection<String>): List<String> {
        val key = scopeKey() ?: return emptyList()
        val owned = (trackIds.intersect(automaticIds()) - pinned(key) - retained(key)).toList()
        if (!allowed()) return emptyList()
        owned.forEach { manager.removeDownload("${owner()}auto:$it") }
        return owned
    }

    private var resumedFor: String? = null

    suspend fun stopSelective() = withContext(Dispatchers.Main.immediate) {
        resumedFor = null
        suspended = true
        manager.pauseDownloads()
        manager.currentDownloads.forEach { manager.setStopReason(it.request.id, WAIT_FOR_SELECTION) }
        awaitIdle(manager)
    }

    suspend fun resumeSelective() = withContext(Dispatchers.Main.immediate) {
        suspended = false
        if (!allowed()) return@withContext
        val prefix = owner() ?: return@withContext
        if (resumedFor == prefix) return@withContext
        resumedFor = prefix
        val manual = pinned(scopeKey() ?: return@withContext)
        manager.currentDownloads.forEach { download ->
            val request = download.request
            val id = request.id.substringAfterLast(':')
            val resume = request.id.startsWith(prefix) && completed(id) == null &&
                (request.id.startsWith(prefix + "manual:") || id in manual)
            if (!resume && download.stopReason == Download.STOP_REASON_NONE)
                manager.setStopReason(request.id, WAIT_FOR_SELECTION)
            else if (resume && download.stopReason == WAIT_FOR_SELECTION)
                manager.setStopReason(request.id, Download.STOP_REASON_NONE)
        }
        manager.resumeDownloads()
    }

    suspend fun awaitIdle() = withContext(Dispatchers.Main) { awaitIdle(manager) }

    private fun missing(tracks: List<Track>) =
        if (!allowed()) emptyList()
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
        if (!allowed()) return
        val key = scopeKey() ?: return
        val ids = trackIds.toSet()
        reasons.edit().putStringSet("manual:$key", pinned(key) - ids)
            .putStringSet("retained:$key", retained(key) - ids).apply()
        removed.update { it + 1 }
        libraryOwner()?.let { library.remove(it, trackIds) }
        indexed.values.filter { visible(it) && it.track?.id in trackIds }.forEach {
            DownloadService.sendRemoveDownload(context, OfflineService::class.java, it.download.request.id, false)
        }
    }

    internal fun release() {
        main.removeCallbacksAndMessages(null)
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
        const val WAIT_FOR_SELECTION = 2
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
