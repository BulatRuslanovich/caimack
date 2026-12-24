// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack

import app.caimack.storage.replaceFile
import androidx.core.content.edit
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import app.caimack.storage.sha256
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.UUID
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import app.caimack.api.CaimackApi
import app.caimack.api.Media
import app.caimack.api.PlaybackSignal
import app.caimack.api.RadioRequest
import app.caimack.api.RadioBatch
import app.caimack.api.Track
import app.caimack.api.UserSettings
import app.caimack.audiobooks.AudiobookAccount
import app.caimack.audiobooks.AudiobookApi
import app.caimack.audiobooks.AudiobookPlayback
import app.caimack.audiobooks.AudiobookStore
import app.caimack.playback.Downloads
import app.caimack.playback.EqualizerSettings
import app.caimack.playback.Favorites
import app.caimack.playback.PlaybackPrefs
import app.caimack.playback.PlayerConnection
import app.caimack.playback.ConnectPlayback
import app.caimack.playback.RadioSession
import app.caimack.playback.Signals
import app.caimack.playback.SleepTimer
import app.caimack.playback.StreamCache
import app.caimack.session.PersistentCookieJar
import app.caimack.ui.Appearance
import app.caimack.ui.RecentSearches
import app.caimack.session.Server
import app.caimack.session.Session
import app.caimack.session.SessionAuthenticator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import app.caimack.sync.SyncStore
import app.caimack.sync.SyncAction
import app.caimack.sync.OfflineCatalog
import app.caimack.sync.LibrarySync
import app.caimack.sync.PlaybackSync
import app.caimack.sync.SyncScheduler
import app.caimack.session.SessionState
import java.io.IOException
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

class AppContainer(context: Context) {
    val recommendationsEnabled = MutableStateFlow(false)
    private val audiobookExperimentPreferences = context.getSharedPreferences("server_experiments", Context.MODE_PRIVATE)
    private val audiobookExperiment = MutableStateFlow(false)
    private val audiobookExperimentRefresh = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var audiobookExperimentStreamOwner: AudiobookAccount? = null
    val audiobooksEnabled = audiobookExperiment.asStateFlow()
    internal data class ServerVersion(val address: HttpUrl, val version: String?)

    private val serverVersionState = MutableStateFlow<ServerVersion?>(null)
    internal val serverVersion = serverVersionState.asStateFlow()
    private val capabilitiesRefresh = Mutex()
    private var capabilitiesFor: HttpUrl? = null

    suspend fun refreshCapabilities() = capabilitiesRefresh.withLock {
        val address = server.url.value ?: return@withLock
        if (address != capabilitiesFor) {
            recommendationsEnabled.value = false
            serverVersionState.value = null
        }
        try {
            val response = api.capabilities()
            val capabilities = response.body() ?: throw HttpException(response)
            if (server.url.value == address) {
                recommendationsEnabled.value = capabilities.recommendationsEnabled
                capabilitiesFor = address
                // Offline sync can synthesize a config response to preserve recommendations.
                serverVersionState.value = if (response.raw().networkResponse != null) {
                    ServerVersion(address, capabilities.version?.trim())
                } else null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (server.url.value == address) serverVersionState.value = null
            throw error
        }
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val updates = app.caimack.updates.AppUpdates(context.applicationContext, scope)

    val preferences: DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("caimack") }

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    val server = Server(preferences) { appearance.language.ifEmpty { Locale.getDefault().toLanguageTag() } }

    val syncStore = SyncStore(context.applicationContext, json, server, deferLoad = true)
    private val offlineCatalog = OfflineCatalog(syncStore) { SyncScheduler.schedule(context,soon=true) }
    val sync: LibrarySync by lazy {
        LibrarySync(context.applicationContext, syncStore, server, { downloads }, ::syncAccepted) { http }
    }

    private fun syncAccepted() {
        val owner = accountKey ?: return
        val catalog = syncStore.catalogIndex() ?: return
        val liked = catalog.byId.filterValues { it["isFavorite"]?.jsonPrimitive?.booleanOrNull == true }.keys
        downloads.rememberFavorites(owner, liked.toSet())
        favorites.acceptServerLikes()
        recommendationsEnabled.value = syncStore.snapshot?.get("recommendationsEnabled")?.jsonPrimitive?.booleanOrNull ?: false
    }

    private val downloadMode = Mutex()

    internal suspend fun setFullSync(context: Context, user: app.caimack.api.User, enabled: Boolean) = downloadMode.withLock {
        val owner = checkNotNull(accountKey)
        fun checkAccount() {
            check(owner == accountKey && (session.state.value as? SessionState.SignedIn)?.user?.id == user.id) {
                context.getString(R.string.sync_wrong_owner)
            }
        }
        checkAccount()
        val restoringAutomatic = !enabled && syncStore.active
        try {
            if (enabled) {
                favoriteDownloads.stop()
                downloads.stopSelective()
                checkAccount()
                syncStore.configure(user)
            } else {
                sync.pause()
                sync.awaitStopped()
            }
            checkAccount()
            syncStore.enable(enabled)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (!syncStore.active && accountKey != null) downloads.resumeSelective()
                app.caimack.playback.Background.schedule(context, restoringAutomatic)
                SyncScheduler.schedule(context, reset = true)
            }
        }
    }

    private val cookies = PersistentCookieJar(preferences, scope)
    val connectionPreferences = app.caimack.session.ConnectionPreferences(context.applicationContext)
    private val localHttp = app.caimack.session.LocalHttpPolicy(
        { connectionPreferences.allowLocalHttp.value }, { server.url.value },
    )
    @Volatile private var loggingOut = false
    private fun playbackOwner(): PlaybackSync.Owner? {
        if (loggingOut) return null
        val user = (session.state.value as? SessionState.SignedIn)?.user ?: return null
        return server.url.value?.let { PlaybackSync.Owner(it, user.id) }
    }
    private val playbackSync by lazy {
        PlaybackSync(File(context.filesDir, "playback-sync"), json, api, ::playbackOwner)
    }

    private data class LocalCatalogVersion(
        val downloads: Map<String, app.caimack.playback.Offline>,
        val library: Long,
        val favorites: Long,
        val sync: Long,
        val catalog: Long,
        val artwork: Long,
    )

    val libraryCache by lazy { app.caimack.playback.LibraryCache(File(context.filesDir, "library-cache"),
        { (session.state.value as? SessionState.SignedIn)?.let { "${server.url.value}|${it.user.id}" } },
        { downloadedCatalog.localSnapshot() }, json, edits = playbackSync::edits,
        confirmed = playbackSync::confirmed, observed = playbackSync::observed,
        favoriteIds = { if (syncStore.active) null else downloads.favoriteIds() },
        localVersion = {
            LocalCatalogVersion(downloads.state.value, downloads.library.revision.value, downloads.favoriteRevision.value, syncStore.catalogRevision.value,
                downloadedCatalog.catalogRevision.value, downloadedCatalog.revision.value)
        }, probeConnection = ::probeLibraryConnection) }

    val http: OkHttpClient = OkHttpClient.Builder()
        .followSslRedirects(false)
        .cookieJar(cookies)
        .addInterceptor(server.interceptor)
        .addInterceptor(offlineCatalog.interceptor)
        .addInterceptor { playbackSync.interceptor.intercept(it) }
        .addInterceptor { libraryCache.interceptor.intercept(it) }
        .addInterceptor(localHttp.interceptor)
        .addNetworkInterceptor(localHttp.networkInterceptor)
        .authenticator(SessionAuthenticator(server, { http }) { session.expire() })
        .build()

    private val offlineReadsHttp = http.newBuilder().dispatcher(Dispatcher()).build()

    private val retrofit = Retrofit.Builder()
        .baseUrl(Server.PLACEHOLDER)
        .callFactory { request ->
            val client = if (libraryCache.isOfflineRead(request)) offlineReadsHttp else http
            client.newCall(request)
        }
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()

    val api: CaimackApi = retrofit.create(CaimackApi::class.java)

    val session = Session(api, server, cookies, json, { deviceName }, syncStore::offlineUser,
        onLogin = { user -> syncStore.login(user); loggingOut = false },
        onLogout = {
            loggingOut = true
            favoriteDownloads.stop()
            syncStore.logout()
        })

    private data class ArtworkIndex(val owner: String, val paths: Map<String, String>)
    private val artworkIndex = MutableStateFlow<ArtworkIndex?>(null)
    val artworkIndexRevision = MutableStateFlow(0L)

    private fun localArtwork(path: String) = artworkIndex.value?.takeIf { it.owner == accountKey }?.paths?.get(path)

    val media = Media(server,
        local = ::localArtwork,
        changed = { path ->
            val owner = accountKey
            scope.launch {
                if (owner == accountKey) {
                    downloadedCatalog.invalidateArtwork(path)
                    downloadedCatalog.cacheArtwork(listOf(path), http)
                }
            }
        })

    val settings = MutableStateFlow(UserSettings())
    val playbackDelivery = MutableStateFlow<app.caimack.playback.PlaybackDelivery?>(null)

    val appearance = Appearance(context)
    val haptics = app.caimack.haptics.HapticsPreferences(context)

    val equalizer = EqualizerSettings(context)

    val playbackPrefs = PlaybackPrefs(context)

    val sleepTimer = SleepTimer()

    val openRecap = MutableStateFlow(false)

    val radio = RadioSession(context)

    val recentSearches = RecentSearches(context)

    val tracks = app.caimack.playback.TrackIndex { accountKey }

    val deviceId: String = context.getSharedPreferences("device", Context.MODE_PRIVATE).let { stored ->
        stored.getString("id", null) ?: UUID.randomUUID().toString().also { stored.edit().putString("id", it).apply() }
    }

    val deviceName: String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    val listeningSession: String = UUID.randomUUID().toString()

    private val activityWriter = app.caimack.sync.ActivityWriter(scope) { owner, batch ->
        val key = sha256(owner.address.toString() + "\n" + owner.userId)
        if (syncStore.append(batch, key)) SyncScheduler.schedule(context, activity = true)
        else playbackSync.append(owner, batch)
    }

    val signals = Signals(api, scope, listeningSession) { kind, payload, occurredAt ->
        playbackOwner()?.let { owner ->
            activityWriter.offer(owner, SyncAction(kind = kind, occurredAt = occurredAt, payload = payload))
        }
        // Never send an unowned event with the credentials of a later session.
        true
    }

    val favorites = Favorites(api, scope, signals, identity = { accountKey }, savedPreference = { owner, id ->
        if (syncStore.active) syncStore.favorite(id) else playbackSync.favorite(owner, id)
    }, changed = { id, liked -> if (!syncStore.active) downloads.rememberLike(id, liked) })

    internal val favoriteDownloads = app.caimack.playback.FavoriteDownloads(this)

    val downloads: Downloads by lazy {
        Downloads(
            context.applicationContext, http, server, json, { syncStore.downloadOwner }, { accountKey },
            deferLoad = true,
            prepareMode = {
                indexesReady.await()
                downloadMode.withLock { applyDownloadMode() }
            },
        ) { !loggingOut && !syncStore.active }
    }

    private suspend fun applyDownloadMode() {
        val user = (session.state.value as? SessionState.SignedIn)?.user?.takeUnless { loggingOut }
        syncStore.session(user)
        if (user == null || syncStore.active) downloads.stopSelective() else downloads.resumeSelective()
    }

    internal val streamCache by lazy { StreamCache(context.applicationContext, http, ::playbackOwner) }

    private val indexesReady = kotlinx.coroutines.CompletableDeferred<Unit>()

    internal suspend fun restore() {
        val manager = kotlinx.coroutines.withContext(Dispatchers.Main) { downloads }
        kotlinx.coroutines.coroutineScope {
            launch(Dispatchers.IO) { syncStore.initialize() }
            launch(Dispatchers.IO) { manager.initialize() }
        }
        indexesReady.complete(Unit)
        session.restore()
    }

    fun synchronizedTracks(): List<Track> = syncStore.tracks(
        downloads.originalIds()
    )

    fun cachedArtwork(url: String): String? {
        val address = server.url.value?.toString() ?: return null
        if (!url.startsWith(address)) return null
        return localArtwork(url.removePrefix(address).substringBefore('?'))
    }

    val downloadedCatalog by lazy { app.caimack.playback.DownloadedCatalog(File(context.filesDir, "downloaded-catalog"), json,
        { server.url.value?.toString() },
        { synchronizedTracks() + downloads.tracks() },
        syncStore::catalogView,
        { (session.state.value as? SessionState.SignedIn)?.let { "${server.url.value}|${it.user.id}" } },
        legacyArtworkDirectory = File(context.filesDir, "downloaded-artwork")) }

    val accountKey: String?
        get() = (session.state.value as? SessionState.SignedIn)?.let { "${server.url.value}|${it.user.id}" }

    val downloadedLyrics by lazy { app.caimack.playback.DownloadedLyrics(
        File(context.filesDir, "downloaded-lyrics"), json, { accountKey },
        { downloads.tracks().mapTo(hashSetOf()) { it.id } },
        api::lyrics,
        hasDownload = { downloads.completed(it) != null },
    ) }

    suspend fun lyrics(id: String, refresh: Boolean = false): app.caimack.api.Lyrics =
        downloadedLyrics.load(id, offline = libraryCache.offline.value || (syncStore.active && !refresh)) {
            if (syncStore.active || downloads.completed(id) != null) syncStore.lyrics(id) else null
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val localLibrary by lazy {
        val account = combine(session.state, server.url) { _, _ -> accountKey }.distinctUntilChanged()
        combine(downloads.state, downloads.library.revision, syncStore.catalogRevision, downloadedCatalog.catalogRevision, account) { entries, _, _, _, owner ->
            entries to owner
        }.mapLatest { (entries, owner) ->
            indexesReady.await()
            // This flow runs on the container's IO scope, never during composition.
            if (owner == null || owner != accountKey) return@mapLatest app.caimack.playback.LocalLibrary()
            syncStore.session((session.state.value as? SessionState.SignedIn)?.user)
            val privateTracks = downloads.libraryEntries().filter { it.done }.mapNotNull { it.track }
            val synced = syncStore.tracks(downloads.originalIds())
            val songs = entries.values.filter { it.done && downloads.visible(it) }.mapNotNull { it.track }
            val all = (synced + privateTracks + songs).distinctBy { it.id }
            val result = app.caimack.playback.LocalLibrary(owner, all.mapTo(hashSetOf()) { it.id }, synced,
                downloadedCatalog.availableCollections(all), syncStore.audioBytes(), all)
            syncStore.reportAvailable(synced.size)
            if (owner == accountKey) result else app.caimack.playback.LocalLibrary()
        }.stateIn(scope, SharingStarted.Eagerly, app.caimack.playback.LocalLibrary())
    }

    val player = PlayerConnection(context.applicationContext, media, tracks, radio, signals)
    val connect by lazy { ConnectPlayback(context.applicationContext, this) }

    internal fun audiobookAccount(): AudiobookAccount? = playbackOwner()?.let { AudiobookAccount(it.address, it.userId) }
    internal val audiobookAccounts get() = combine(session.state, server.url, audiobooksEnabled) { _, _, enabled ->
        if (enabled) audiobookAccount() else null
    }.distinctUntilChanged()
    internal val audiobookStore by lazy {
        AudiobookStore(File(context.filesDir, "audiobooks"), json, http, retrofit.create(AudiobookApi::class.java),
            scope, ::audiobookAccount, audiobookAccounts) { audiobooksEnabled.value }
    }
    internal val audiobookPlayback by lazy {
        AudiobookPlayback(context.applicationContext, scope, audiobookStore, {
            if (audiobooksEnabled.value) audiobookAccount() else null
        }, connect::pauseForAudiobook, connect::routeBook, player.requests::invalidate)
    }

    private fun applyAudiobookExperiment(enabled: Boolean) {
        if (!enabled && audiobooksEnabled.value) {
            audiobookPlayback.pauseForMusic()
            audiobookPlayback.openFromNotification.value = false
        }
        audiobookExperiment.value = enabled
    }

    internal fun receiveAudiobookExperiment(owner: AudiobookAccount, enabled: Boolean): Boolean {
        if (audiobookAccount() != owner) return false
        audiobookExperimentStreamOwner = owner
        audiobookExperimentPreferences.edit { putBoolean(owner.server.toString(), enabled) }
        val changed = enabled != audiobooksEnabled.value
        applyAudiobookExperiment(enabled)
        if (enabled && !changed) audiobookStore.requestRefreshIfStale()
        return changed
    }

    private val artworkRefresh = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val lyricsRefresh = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    fun refreshDownloadMetadata() {
        artworkRefresh.trySend(Unit)
        lyricsRefresh.trySend(Unit)
    }

    fun setAllowLocalHttp(value: Boolean) {
        connectionPreferences.setAllowLocalHttp(value)
        if (!value && server.url.value?.scheme == "http") {
            http.dispatcher.cancelAll()
            offlineReadsHttp.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            libraryCache.offline.value = true
        } else if (value) {
            refreshLibraryConnection()
            refreshDownloadMetadata()
        }
    }

    private val connectionProbe = kotlinx.coroutines.sync.Mutex()
    private val probeGeneration = java.util.concurrent.atomic.AtomicLong()
    fun refreshLibraryConnection() {
        playbackSync.request()
        audiobookExperimentRefresh.trySend(Unit)
        if (audiobooksEnabled.value) audiobookStore.requestRefresh()
        probeLibraryConnection()
    }

    private fun probeLibraryConnection() {
        val generation = probeGeneration.incrementAndGet()
        scope.launch {
            connectionProbe.lock()
            try {
                if (session.state.value is SessionState.SignedIn && generation == probeGeneration.get())
                    withTimeoutOrNull(5_000) { runCatching { api.me() } }
            }
            finally { connectionProbe.unlock() }
        }
    }

    fun locallyAvailable(id: String): Boolean = downloads.completed(id) != null || syncStore.audio(id) != null
    fun playable(tracks: List<Track>): List<Track> = if (libraryCache.offline.value) tracks.filter { locallyAvailable(it.id) } else tracks


    init {
        playbackSync.start(scope)
        scope.launch {
            indexesReady.await()
            combine(localLibrary, downloadedCatalog.revision, syncStore.artworkRevision) { library, _, _ -> library }
                .collectLatest { library ->
                    val owner = library.account ?: return@collectLatest
                    if (owner != accountKey) return@collectLatest
                    kotlinx.coroutines.delay(150)
                    val paths = downloadedCatalog.artworkIndex(library.availableTracks).toMutableMap()
                    if (syncStore.downloadOwner != null) syncStore.index.assets.forEach { (path, version) ->
                        val file = syncStore.assetFile(path, version)
                        if (file.isFile) paths[path] = file.toURI().toString()
                    }
                    library.availableTracks.forEach { track ->
                        paths["api/albums/${track.albumId}/cover"]?.let { paths.putIfAbsent("api/tracks/${track.id}/cover", it) }
                    }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (owner == accountKey) {
                        artworkIndex.value = ArtworkIndex(owner, paths)
                        artworkIndexRevision.value++
                    }
                }
        }
        scope.launch(Dispatchers.Main) {
            combine(session.state, server.url) { state, address ->
                val user = (state as? SessionState.SignedIn)?.user
                if (address != null && user != null) AudiobookAccount(address, user.id) else null
            }.distinctUntilChanged().collectLatest { owner ->
                if (owner == null || audiobookExperimentStreamOwner != owner) {
                    audiobookExperimentStreamOwner = null
                    applyAudiobookExperiment(false)
                }
                if (owner == null) return@collectLatest
                val key = owner.server.toString()
                var first = true
                audiobookExperimentRefresh.trySend(Unit)
                for (signal in audiobookExperimentRefresh) {
                    if (audiobookExperimentStreamOwner == owner) continue
                    val remote = try {
                        withTimeoutOrNull(4_000) {
                            val response = api.audiobookExperiment()
                            when {
                                response.code() == 404 -> false
                                response.isSuccessful -> response.body()?.enabled
                                else -> null
                            }
                        }
                    } catch (_: IOException) {
                        null
                    } catch (error: kotlinx.serialization.SerializationException) {
                        android.util.Log.w("Caimack", "Invalid audiobook experiment response", error)
                        null
                    }
                    if (audiobookAccount() != owner || audiobookExperimentStreamOwner == owner) continue
                    if (remote != null) audiobookExperimentPreferences.edit { putBoolean(key, remote) }
                    if (remote != null || first) {
                        applyAudiobookExperiment(remote ?: audiobookExperimentPreferences.getBoolean(key, false))
                    }
                    first = false
                }
            }
        }
        scope.launch {
            for (request in lyricsRefresh) {
                val owner = accountKey ?: continue
                // The first response can contain only line timing while word timing
                // is being fetched by the server. Persist the richer response too.
                for (attempt in 0 until 5) {
                    if (accountKey != owner) break
                    val ids = kotlinx.coroutines.withContext(Dispatchers.Main) {
                        downloads.state.value.values.filter { downloads.visible(it) }.mapNotNull { it.track?.id }
                    }
                    if (!downloadedLyrics.refresh(ids)) break
                    if (attempt < 4) kotlinx.coroutines.delay(15_000)
                }
            }
        }

        scope.launch {
            for (request in artworkRefresh) {
                if (session.state.value !is SessionState.SignedIn) continue
                val songs = kotlinx.coroutines.withContext(Dispatchers.Main) {
                    downloads.state.value.values.filter { downloads.visible(it) }.mapNotNull { it.track }
                }
                downloadedCatalog.cacheTrackArtwork(songs, http)
            }
        }
        scope.launch {
            session.state.first { it is SessionState.SignedIn }
            val state = kotlinx.coroutines.withContext(Dispatchers.Main) { downloads.state }
            state.map { entries -> entries.values.mapNotNull { entry -> entry.track?.let { it to entry.done } }.toSet() }
                .distinctUntilChanged().collect { refreshDownloadMetadata() }
        }
        player.remoteRoute = { command -> connect.route(command) }
        player.remoteSelected = { connect.isRemote }
        scope.launch {
            var lastOwner: String? = null
            combine(session.state, server.url) { state, _ -> state }.collect { state ->
                indexesReady.await()
                if (lastOwner != null && lastOwner != accountKey) sync.stop()
                lastOwner = accountKey
                tracks.refreshOwner()
                favorites.refreshAccount()
                if (favoriteDownloads.state.value.owner != accountKey) favoriteDownloads.stop()
                downloads.refreshOwner()
                downloadMode.withLock {
                    applyDownloadMode()
                    app.caimack.playback.Background.schedule(context)
                }
                if (state is SessionState.SignedIn) {
                    refreshDownloadMetadata()
                    refreshLibraryConnection()
                }
                if(syncStore.active) {
                    recommendationsEnabled.value=syncStore.snapshot?.get("recommendationsEnabled")?.jsonPrimitive?.booleanOrNull ?: false
                    SyncScheduler.schedule(context, soon = true)
                } else if (state !is SessionState.Restoring) SyncScheduler.schedule(context)
            }
        }
    }

    val queue = AtomicFile(File(context.filesDir, "queue.json"))
    internal val queueIo = Dispatchers.IO.limitedParallelism(1)

    internal val progressFile = File(context.filesDir, "queue-progress.json")
    private var writtenRevision: String? = null
    internal val queueWriter = app.caimack.playback.QueueWriter<app.caimack.playback.Checkpoint>(
        CoroutineScope(scope.coroutineContext + queueIo)
    ) { checkpoint ->
        val saved = checkpoint.queue
        if (saved.tracks.isEmpty()) {
            java.nio.file.Files.deleteIfExists(queue.baseFile.toPath())
            queue.delete()
            progressFile.delete()
            writtenRevision = null
        } else {
            if (writtenRevision != saved.revision) {
                replaceFile(queue.baseFile) {
                    it.write(json.encodeToString(app.caimack.playback.SavedQueue.serializer(), saved).encodeToByteArray())
                }
                writtenRevision = saved.revision
            }
            replaceFile(progressFile) {
                it.write(json.encodeToString(app.caimack.playback.QueueProgress.serializer(), checkpoint.progress).encodeToByteArray())
            }
        }
    }

    suspend fun flushSignals() {
        withTimeoutOrNull(SIGNALS_FLUSH_WAIT_MS) {
            activityWriter.drain()
            signals.send()
            playbackSync.flush()
        }
    }

    internal fun beginPlaybackRequest(): () -> Boolean {
        val current = player.requests.begin()
        val sameDevice = connect.captureSelection()
        val owner = accountKey
        return { current() && sameDevice() && accountKey == owner }
    }

    // The caller reserves the request at the tap, before dispatching any work.
    internal suspend fun startRadioIfCurrent(current: () -> Boolean, seed: Track? = null, onFailure: () -> Unit = {}) {
        if (!current()) return
        val batch = withContext(Dispatchers.IO) {
            val mode = if (seed == null) "personal" else "track"
            try {
                radio(RadioRequest(seed?.id, emptyList(), radioMode = mode))
            } catch (_: Exception) {
                ensureActive()
                null
            }
        }
        if (!current()) return
        when {
            batch == null || (seed == null && batch.tracks.isEmpty()) -> onFailure()
            seed != null -> player.startRadio(seed, batch)
            else -> player.playMyRadio(batch)
        }
    }

    suspend fun radio(request: RadioRequest): RadioBatch {
        val playlist = request.playlistId != null
        val downloaded = !playlist && request.seedTrackId == null && syncStore.active &&
            syncStore.snapshot?.containsKey("radio") == true
        if (!playlist) {
            if (libraryCache.offline.value && request.seedTrackId == null) return localRadio(request)
            if (syncStore.active && !sync.network.available()) return offlineRadio(request)
        }
        return try {
            kotlinx.coroutines.withTimeout(8_000) {
                if (!playlist) {
                    refreshCapabilities()
                    if (!recommendationsEnabled.value && downloaded) return@withTimeout offlineRadio(request)
                    check(recommendationsEnabled.value) { "Recommendations module is disabled" }
                }
                flushSignals()
                val mode = request.radioMode
                val session = request.sessionId ?: if (mode == "autoplay") listeningSession else java.util.UUID.randomUUID().toString()
                val batch = api.radio(request.copy(
                    sessionId = session,
                    radioClient = "android",
                    transitionFromTrackId = request.transitionFromTrackId ?: request.seedTrackId,
                )).copy(mode = mode, sessionId = session)
                if (batch.tracks.isEmpty() && downloaded) return@withTimeout offlineRadio(request)
                batch
            }
        } catch (error: IOException) {
            if (downloaded) offlineRadio(request) else throw error
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            if (downloaded) offlineRadio(request) else throw error
        } catch (error: retrofit2.HttpException) {
            if (downloaded && (error.code() >= 500 || error.code() == 401)) offlineRadio(request) else throw error
        }
    }

    private fun localRadio(request: RadioRequest): RadioBatch {
        val library = localLibrary.value
        if (library.account != accountKey) return RadioBatch()
        val seen = request.exclude.toMutableSet()
        val ranked = if (syncStore.active) syncStore.snapshot?.get("radio")?.let { json.decodeFromJsonElement<RadioBatch>(it) } else null
        val tracks = buildList {
            ranked?.tracks.orEmpty().forEach { if (it.track.id in library.trackIds && seen.add(it.track.id)) add(it) }
            library.availableTracks.shuffled().forEach { if (seen.add(it.id)) add(app.caimack.api.RecommendedTrack(it)) }
        }
        return RadioBatch(tracks, offline = true)
    }

    private fun offlineRadio(request: RadioRequest): RadioBatch {
        check(request.seedTrackId==null) { "Only general radio is synchronized for offline playback" }
        val value = syncStore.snapshot?.get("radio") ?: throw IOException("Radio has not been synchronized yet")
        val batch = json.decodeFromJsonElement<RadioBatch>(value)
        return batch.copy(offline = true, tracks=batch.tracks.filter { locallyAvailable(it.track.id) && it.track.id !in request.exclude }.take(100),seedTrackId=null)
    }

    fun shelfShown(source: String) =
        signals.add(PlaybackSignal("shelfShown", null, 0, occurredAt = Instant.now().toString(), sessionId = listeningSession, source = source))

    private companion object {
        const val SIGNALS_FLUSH_WAIT_MS = 1_500L
    }
}
