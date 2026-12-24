// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.content.Context
import android.os.Bundle
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.core.util.readText
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.caimack.AppContainer
import app.caimack.R
import app.caimack.api.HomeBlock
import app.caimack.api.RadioRequest
import app.caimack.api.Track
import app.caimack.session.SessionState
import app.caimack.ui.Appearance
import app.caimack.ui.reasonText
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.FileNotFoundException
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

@OptIn(UnstableApi::class)
class LibraryTree(
    context: Context,
    private val container: AppContainer,
    private val onQueueJump: (Int, String) -> Unit,
    private val onExplicitNext: () -> Unit,
    private val resolve: (MediaItem) -> MediaItem,
) : MediaLibrarySession.Callback {
    private val lifetime = kotlinx.coroutines.SupervisorJob(container.scope.coroutineContext[kotlinx.coroutines.Job])
    private val commands = java.util.concurrent.atomic.AtomicLong()
    private val appPackage = context.packageName

    fun release() { lifetime.cancel() }

    private val strings = Appearance.localized(context)
    private val browserScope = kotlinx.coroutines.CoroutineScope(container.scope.coroutineContext + lifetime)
    private val lists = LruCache<Pair<String?, String>, List<Track>>(24)
    private fun cached(id: String) = lists[container.accountKey to id]
    private val searches = LruCache<String, SearchResult>(SEARCH_CACHE_SIZE)

    private data class SearchResult(
        val browser: MediaSession.ControllerInfo,
        val query: String,
        val account: String,
        val tracks: List<Track>,
    )

    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
        MediaSession.ConnectionResult.accept(
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(FAVORITE, Bundle.EMPTY))
                .add(SessionCommand(SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(REPEAT, Bundle.EMPTY))
                .add(SessionCommand(QUEUE_JUMP, Bundle.EMPTY))
                .build(),
            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS,
        )

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlayerCommandRequest(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        playerCommand: Int,
    ): Int {
        // Platform media bridges can keep the music session even after the audiobook takes over.
        // A play request to that paused session must not take audio focus from the book.
        if (playerCommand == Player.COMMAND_PLAY_PAUSE &&
            controller.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
            !session.player.playWhenReady &&
            !session.isAutomotiveController(controller) && !session.isAutoCompanionController(controller)) {
            val book = container.audiobookPlayback.state.value
            if (book != null && (book.playing || book.buffering)) return SessionError.ERROR_INVALID_STATE
        }
        // App commands are counted at the tap, before the controller posts them to the session.
        if (controller.packageName != appPackage || session.isMediaNotificationController(controller)) {
            when (playerCommand) {
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD -> container.player.requests.invalidate()
            }
        }
        if (playerCommand == Player.COMMAND_SEEK_TO_NEXT || playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
            onExplicitNext()
        }
        return SessionResult.RESULT_SUCCESS
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val player = session.player
        when (customCommand.customAction) {
            FAVORITE -> {
                val track = player.currentMediaItem?.mediaId?.let { container.tracks[it] }
                    ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                container.favorites.toggle(track)
            }
            SHUFFLE -> player.shuffleModeEnabled = !player.shuffleModeEnabled
            REPEAT -> player.repeatMode = when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            QUEUE_JUMP -> {
                val index = args.getInt("index", -1)
                val id = args.getString("trackId")
                if (id == null || runCatching { onQueueJump(index, id) }.isFailure) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
            }
            else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        browserScope.launch {
            if (!signedIn()) return@launch
            val owner = container.accountKey
            val settings = runCatching { container.api.settings() }.getOrNull() ?: return@launch
            coroutineContext.ensureActive()
            if (owner == container.accountKey) container.settings.value = settings
        }
        val limit = params?.extras?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, ROOT_TAB_COUNT)
            ?: ROOT_TAB_COUNT
        // Legacy child requests need not repeat the connection hints.
        val root = "$ROOT_PREFIX${limit.coerceIn(0, ROOT_TAB_COUNT)}"
        return Futures.immediateFuture(LibraryResult.ofItem(folder(root, strings.getString(R.string.app_name)), params))
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        if (!signedIn()) return@future LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED)

        val owner = container.accountKey
        val items = try {
            when {
                parentId.startsWith(ROOT_PREFIX) ->
                    tabLimit(parentId).let { rootTabs(it).take(it) }.browserSlice(page, pageSize)
                parentId.startsWith(FOR_YOU_PREFIX) -> {
                    val limit = tabLimit(parentId)
                    (listOf(radio()) + rootTabs(limit).drop(limit.coerceAtLeast(1)) + recommendations()).browserSlice(page, pageSize)
                }
                parentId == LIBRARY -> listOf(
                    folder(PLAYLISTS, strings.getString(R.string.nav_playlists)),
                    folder(ALBUMS, strings.getString(R.string.nav_albums)),
                    folder(RECENT, strings.getString(R.string.nav_recently_played)),
                ).browserSlice(page, pageSize)
                parentId == PLAYLISTS -> container.api.playlists().browserSlice(page, pageSize).map {
                    folder(PLAYLIST + it.id, it.name, it.ownerName, container.media.playlistCover(it.id, it.hasCover, it.coverTrackId, small = true))
                }
                parentId == ALBUMS -> browserPage(page, pageSize) { container.api.albums(it, LIMIT) }.map {
                    folder(ALBUM + it.id, it.title, it.artistName, container.media.albumCover(it, small = true))
                }
                parentId == FAVORITES || parentId == RECENT -> {
                    val tracks = browserPage(page, pageSize) {
                        if (parentId == FAVORITES) container.api.favorites(it, LIMIT) else container.api.recentlyPlayed(it, LIMIT)
                    }
                    if (owner != container.accountKey) throw CancellationException("Account changed")
                    val context = "$parentId:$page:$pageSize"
                    lists.put(container.accountKey to context, tracks)
                    tracks.forEach { container.tracks[it.id] = it }
                    tracks.map { playable(context, it) }
                }
                else -> (cached(parentId)?.takeIf { page > 0 } ?: tracksOf(parentId))
                    .browserSlice(page, pageSize).map { playable(parentId, it) }
            }
        } catch (failure: Exception) {
            return@future LibraryResult.ofError(libraryError(failure))
        }

        LibraryResult.ofItemList(items, params)
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val (parent, id) = mediaId.split(SEPARATOR, limit = 2).let { it.first() to it.getOrNull(1) }
        val track = id?.let { browsedTrack(parent, it) }
            ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        return Futures.immediateFuture(LibraryResult.ofItem(playable(parent, track), null))
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = future {
        val account = if (signedIn()) container.accountKey else null
        val found = try {
            checkNotNull(account)
            search(query).also { check(account == container.accountKey) }
        } catch (failure: Exception) {
            val error = libraryError(failure)
            // The legacy bridge completes its pending search only after this notification.
            publishSearch(session, browser, query, params, account, emptyList())
            return@future LibraryResult.ofError(error)
        }
        publishSearch(session, browser, query, params, account, found)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val account = container.accountKey
            ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED))
        val match = searches.snapshot().entries.lastOrNull { (_, result) ->
            result.browser == browser && result.query == query && result.account == account
        }
        val found = match?.let { (id, result) -> result.tracks.browserSlice(page, pageSize).map { playable(id, it) } }.orEmpty()
        return Futures.immediateFuture(LibraryResult.ofItemList(found, params))
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> {
        val query = mediaItems.singleOrNull()?.requestMetadata?.searchQuery
            ?: return try {
                Futures.immediateFuture(mediaItems.map { resolve(hydrate(it)) }.toMutableList())
            } catch (failure: IllegalArgumentException) {
                Futures.immediateFailedFuture(failure)
            }
        return future {
            check(signedIn()) { "Signed out" }
            search(query).map { resolve(it.toMediaItem(container.media)) }.toMutableList()
        }
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val generation = commands.incrementAndGet()
        val single = mediaItems.singleOrNull()
        val query = single?.requestMetadata?.searchQuery
        val browsed = single?.mediaId?.takeIf { SEPARATOR in it }?.split(SEPARATOR, limit = 2)
        val radio = single?.mediaId == RADIO
        val picked = single?.mediaId?.takeIf { it.startsWith(PICK) }

        if (query == null && browsed == null && !radio && picked == null) {
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(mediaItems.map { resolve(hydrate(it)) }, startIndex, startPositionMs),
            )
        }

        return future {
            check(signedIn()) { "Signed out" }
            val owner = container.accountKey
            val batch = if (radio) container.radio(RadioRequest(null, emptyList(), radioMode = "personal")) else null
            val tracks = when {
                batch != null -> batch.tracks.map { it.track }
                picked != null -> cached(picked) ?: tracksOf(picked)
                query != null -> search(query)
                else -> {
                    val (parent, id) = checkNotNull(browsed)
                    if (parent.startsWith(SEARCH)) {
                        searchTracks(parent).orEmpty()
                    } else {
                        val current = cached(parent) ?: tracksOf(parent)
                        // A refresh may remove a previously visible item before the user taps it.
                        if (current.any { it.id == id }) current else listOfNotNull(container.tracks[id])
                    }
                }
            }
            require(tracks.isNotEmpty()) { "No matching tracks" }
            val start = browsed?.let { (_, id) -> tracks.indexOfFirst { it.id == id } } ?: 0
            require(start >= 0) { "Selected track is unavailable" }
            withContext(Dispatchers.Main) {
                ensureActive()
                if (commands.get() != generation || owner != container.accountKey) throw CancellationException("Stale queue")
                if (batch == null) container.radio.reset() else container.radio.start(null, batch)
            }
            container.tracks.stage(tracks)
            val entries = batch?.radioEntries().orEmpty()
            MediaSession.MediaItemsWithStartPosition(
                tracks.map { resolve(it.toMediaItem(container.media).withRadioEntry(entries[it.id]).withOfflineQueue(batch?.offline == true)) },
                start,
                if (browsed != null) startPositionMs else 0,
            )
        }
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val generation = commands.incrementAndGet()
        return future {
            check(signedIn()) { "Signed out" }
            val owner = container.accountKey
            savedQueue()?.let { (items, radio, modes) ->
                withContext(Dispatchers.Main) {
                    if (commands.get() != generation || owner != container.accountKey) throw CancellationException("Stale resumption")
                    radio?.let { container.radio.restore(it.restoredRadioState()) }
                    mediaSession.player.shuffleModeEnabled = modes.shuffle
                    mediaSession.player.repeatMode = modes.repeat.coerceIn(0, 2)
                }
                items
            } ?: if (isForPlayback &&
                (mediaSession.isAutomotiveController(controller) || mediaSession.isAutoCompanionController(controller))) {
                val tracks = search("")
                check(tracks.isNotEmpty()) { "No default tracks" }
                MediaSession.MediaItemsWithStartPosition(tracks.map { resolve(it.toMediaItem(container.media)) }, 0, 0)
            } else {
                throw NoSuchElementException("No saved queue")
            }
        }
    }

    suspend fun savedQueue(): Triple<MediaSession.MediaItemsWithStartPosition, app.caimack.api.ConnectRadio?, SavedQueue>? {
        if (!signedIn()) return null
        val owner = container.accountKey ?: return null
        val saved = try {
            withContext(container.queueIo) {
                val base = container.json.decodeFromString(SavedQueue.serializer(), container.queue.readText())
                val progress = try {
                    container.json.decodeFromString(QueueProgress.serializer(), container.progressFile.readText())
                } catch (_: java.io.IOException) { null } catch (_: IllegalArgumentException) { null }
                if (progress != null && base.revision.isNotEmpty() && progress.revision == base.revision &&
                    progress.index in base.tracks.indices) {
                    val radio = base.radio
                    val entry = progress.entry
                    base.copy(index = progress.index, positionMs = progress.positionMs,
                        radio = if (entry == null || radio == null) radio else radio.copy(
                            entries = radio.entries + (progress.index.toString() to entry)))
                } else base
            }
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: java.io.IOException) {
            return null
        }
        if (saved.tracks.isEmpty() || (saved.owner != null && saved.owner != owner) || container.accountKey != owner) return null
        container.tracks.stage(saved.tracks)
        return Triple(MediaSession.MediaItemsWithStartPosition(
            preserveQueue(saved.tracks.mapIndexed { index, track ->
                resolve(track.toMediaItem(container.media).withPlaybackCollection(saved.collection).withOfflineQueue(saved.offline)
                    .withRadioEntry(saved.radio?.entries?.get(index.toString())))
            }),
            saved.index.coerceIn(saved.tracks.indices),
            saved.positionMs.coerceAtLeast(0),
        ), saved.radio, saved)
    }

    private suspend fun publishSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
        account: String?,
        tracks: List<Track>,
    ) = withContext(Dispatchers.Main) {
        if (account != null && account == container.accountKey) {
            searches.put(SEARCH + UUID.randomUUID(), SearchResult(browser, query, account, tracks))
        }
        session.notifySearchResultChanged(browser, query, tracks.size, params)
    }

    private fun searchTracks(id: String): List<Track>? = searches.snapshot()[id]
        ?.takeIf { it.account == container.accountKey }?.tracks

    private fun libraryError(failure: Exception): Int {
        if (failure is CancellationException) throw failure
        return if (container.accountKey == null || (failure as? HttpException)?.code() == HTTP_UNAUTHORIZED) {
            SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED
        } else {
            SessionError.ERROR_IO
        }
    }

    private suspend fun search(query: String): List<Track> {
        val owner = container.accountKey
        val tracks = if (query.isBlank()) container.api.homeMix(DAILY).tracks else container.api.search(query, SEARCH_LIMIT).tracks
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (owner != container.accountKey) throw CancellationException("Account changed")
        tracks.forEach { container.tracks[it.id] = it }
        return tracks
    }

    private suspend fun tracksOf(parentId: String): List<Track> {
        val owner = container.accountKey
        val tracks = when {
            parentId.startsWith(PICK_MIX) -> container.api.homeMix(parentId.removePrefix(PICK_MIX)).tracks
            parentId.startsWith(PICK_SHELF) -> container.api.homeFeed().blocks
                .firstOrNull { it.key == parentId.removePrefix(PICK_SHELF) }?.tracks.orEmpty()
            parentId.startsWith("$FAVORITES:") || parentId.startsWith("$RECENT:") -> {
                val (kind, page, size) = parentId.split(':')
                browserPage(page.toInt(), size.toInt()) {
                    if (kind == FAVORITES) container.api.favorites(it, LIMIT) else container.api.recentlyPlayed(it, LIMIT)
                }
            }
            parentId == FAVORITES -> container.api.favorites(1, LIMIT).items
            parentId == RECENT -> container.api.recentlyPlayed(1, LIMIT).items
            parentId == DOWNLOADS -> (container.synchronizedTracks() + container.downloads.tracks()).distinctBy { it.id }
            parentId.startsWith(PLAYLIST) -> container.api.playlist(parentId.removePrefix(PLAYLIST)).tracks
            parentId.startsWith(ALBUM) -> container.api.album(parentId.removePrefix(ALBUM)).tracks
            else -> emptyList()
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (owner != container.accountKey) throw CancellationException("Account changed")
        tracks.forEach { container.tracks[it.id] = it }
        lists.put(container.accountKey to parentId, tracks)
        return tracks
    }

    private fun hydrate(item: MediaItem): MediaItem {
        val id = item.mediaId.substringAfter(SEPARATOR)
        if (id == item.mediaId && item.mediaMetadata.title != null) return item
        val parent = item.mediaId.substringBefore(SEPARATOR)
        val track = browsedTrack(parent, id)
        if (parent.startsWith(SEARCH)) requireNotNull(track) { "Search result is unavailable" }
        return track?.toMediaItem(container.media) ?: item.buildUpon().setMediaId(id).build()
    }

    private fun browsedTrack(parent: String, id: String): Track? =
        if (parent.startsWith(SEARCH)) searchTracks(parent)?.firstOrNull { it.id == id } else cached(parent)?.firstOrNull { it.id == id } ?: container.tracks[id]

    private suspend fun signedIn() = container.session.state.first { it !is SessionState.Restoring } is SessionState.SignedIn

    private fun tabLimit(id: String) = id.substringAfter(':').toIntOrNull()?.coerceIn(0, ROOT_TAB_COUNT)
        ?: ROOT_TAB_COUNT

    // All root entries support the host's browsable-only flag. If fewer tabs fit,
    // the overflow folders remain reachable inside For You.
    private fun rootTabs(limit: Int) = listOf(
        folder("$FOR_YOU_PREFIX$limit", strings.getString(R.string.rec_for_you), grid = true),
        folder(FAVORITES, strings.getString(R.string.nav_favorites)),
        folder(LIBRARY, strings.getString(R.string.nav_library)),
        folder(DOWNLOADS, strings.getString(R.string.downloads_title)),
    )

    private fun folder(id: String, title: String, subtitle: String? = null, artwork: String? = null, grid: Boolean = false) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtworkUri(ArtworkProvider.uriFor(artwork))
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .apply {
                    if (grid) setExtras(Bundle().apply { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM) })
                }
                .build(),
        )
        .build()

    private suspend fun recommendations(): List<MediaItem> = coroutineScope {
        val mixes = listOf(
            DAILY to R.string.home_daily_mix,
            NEW to R.string.home_new_arrivals,
            TOP to R.string.home_top_this_week,
        ).map { (kind, title) -> async { kind to title to runCatching { container.api.homeMix(kind).tracks }.getOrDefault(emptyList()) } }
        val feed = async { runCatching { container.api.homeFeed().blocks }.getOrDefault(emptyList()) }

        val picks = mixes.awaitAll().mapNotNull { (mix, tracks) -> pick(PICK_MIX + mix.first, strings.getString(mix.second), tracks) }
        val shelves = feed.await()
            .filter { it.baseKey in SHELVES && it.albums.isNullOrEmpty() && it.artists.isNullOrEmpty() && it.playlists.isNullOrEmpty() }
            .mapNotNull { block -> pick(PICK_SHELF + block.key, shelfTitle(block), block.tracks.orEmpty()) }

        picks + shelves
    }

    private fun pick(id: String, title: String, tracks: List<Track>): MediaItem? {
        if (tracks.size < MIN_PICK) return null
        tracks.forEach { container.tracks[it.id] = it }
        lists.put(container.accountKey to id, tracks)

        val artists = tracks.map { it.artistName }.distinct()
        val cover = tracks.firstOrNull { it.hasCover }?.let { container.media.cover(it.albumId, it.id, it.hasCover, small = true) }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(artists.take(PICK_ARTISTS).joinToString(", ") + if (artists.size > PICK_ARTISTS) "…" else "")
                    .setArtworkUri(ArtworkProvider.uriFor(cover))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                    .build(),
            )
            .build()
    }

    private fun shelfTitle(block: HomeBlock): String {
        val subject = block.reason?.subject
        return when {
            block.baseKey == "becauseYouListened" && subject != null -> strings.getString(R.string.rec_because_you_listened, subject)
            block.baseKey == "discover" -> strings.getString(R.string.rec_discover)
            else -> block.reason?.let { reasonText(it, strings.resources) } ?: strings.getString(R.string.rec_for_you)
        }
    }

    private fun radio() = MediaItem.Builder()
        .setMediaId(RADIO)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(strings.getString(R.string.radio_mine))
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                .build(),
        )
        .build()

    private fun playable(parentId: String, track: Track): MediaItem {
        val item = track.toMediaItem(container.media)
        return item.buildUpon()
            .setMediaId(parentId + SEPARATOR + track.id)
            .setMediaMetadata(
                item.mediaMetadata.buildUpon()
                    .setArtworkUri(ArtworkProvider.uriFor(
                        container.media.cover(track.albumId, track.id, track.hasCover, small = true),
                        track.albumTitle ?: track.title,
                    ))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            )
            .build()
    }

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        val job = browserScope.launch {
            try {
                val value = block()
                ensureActive()
                result.set(value)
            } catch (cancelled: CancellationException) {
                result.cancel(false)
                throw cancelled
            } catch (failure: Throwable) {
                result.setException(failure)
            }
        }
        result.addListener({ if (result.isCancelled) job.cancel() }, com.google.common.util.concurrent.MoreExecutors.directExecutor())
        job.invokeOnCompletion { if (it is CancellationException) result.cancel(false) }
        return result
    }

    companion object {
        const val FAVORITE = "app.caimack.FAVORITE"
        const val SHUFFLE = "app.caimack.SHUFFLE"
        const val REPEAT = "app.caimack.REPEAT"
        const val QUEUE_JUMP = "app.caimack.QUEUE_JUMP"

        private const val SEPARATOR = "|"
        private const val ROOT_PREFIX = "root:"
        private const val ROOT_TAB_COUNT = 4
        private const val RADIO = "radio"
        private const val FOR_YOU_PREFIX = "for-you:"
        private const val PICK = "pick:"
        private const val PICK_MIX = "pick:mix:"
        private const val PICK_SHELF = "pick:shelf:"
        private val SHELVES = setOf("forYou", "becauseYouListened", "discover")
        private const val MIN_PICK = 4
        private const val PICK_ARTISTS = 3
        private const val FAVORITES = "favorites"
        private const val LIBRARY = "library"
        private const val DOWNLOADS = "downloads"
        private const val PLAYLISTS = "playlists"
        private const val ALBUMS = "albums"
        private const val RECENT = "recent"
        private const val SEARCH = "search:"
        private const val SEARCH_CACHE_SIZE = 32
        private const val PLAYLIST = "playlist:"
        private const val ALBUM = "album:"
        private const val DAILY = "daily"
        private const val NEW = "new"
        private const val TOP = "top"
        private const val LIMIT = 200
        private const val SEARCH_LIMIT = 25
    }
}
