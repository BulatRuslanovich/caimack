// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import kotlin.math.sqrt
import android.os.Bundle
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import app.caimack.AppContainer
import app.caimack.CaimackApp
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.widget.NowPlayingWidget
import app.caimack.api.PlaybackStateReport
import app.caimack.api.RadioRequest
import app.caimack.api.Track
import app.caimack.api.audioUrl
import app.caimack.api.ConnectCommand
import app.caimack.api.ConnectState
import app.caimack.api.ConnectSleep
import app.caimack.session.SessionState
import app.caimack.ui.Appearance
import app.caimack.api.withNetworkRetries
import java.net.HttpURLConnection.HTTP_ACCEPTED
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class SavedQueue(
    val tracks: List<Track>, val index: Int, val positionMs: Long,
    val collection: app.caimack.api.PlaybackCollection? = null,
    val radio: app.caimack.api.ConnectRadio? = null,
    val owner: String? = null,
    val revision: String = "",
    val shuffle: Boolean = false,
    val repeat: Int = Player.REPEAT_MODE_OFF,
    val originalOrder: List<Int> = emptyList(),
    val offline: Boolean = false,
)

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var libraryTree: LibraryTree? = null
    private var session: MediaLibrarySession? = null
    private var queueIds: List<String>? = null
    private var checkpoint: SavedQueue? = null
    private var queueRestore: Job? = null
    private var saveWarnings: Job? = null
    private val fellBack = mutableSetOf<String>()
    private val ticks = Handler(Looper.getMainLooper())
    private var radioGeneration = -1L
    private var radioSeed: String? = null
    private var radioRequest: Job? = null
    private var radioReactions: Job? = null
    private var radioRefresh: Job? = null
    private var listening: String? = null
    private var listeningOffer: String? = null
    private var failures = 0
    private var reportTicks = 0
    private lateinit var signals: Signals
    private lateinit var exclusive: ExclusiveSession
    private var playbackLease = false
    private var outputPlayer: ExoPlayer? = null
    private lateinit var queuePlayback: QueuePlayback
    private lateinit var nextTrackPreload: NextTrackPreload
    private var connectPlayer: ConnectMediaPlayer? = null
    private var connectSession: Job? = null
    private var heart: Job? = null
    private var tone: Job? = null
    private var sleep: Job? = null
    private var leveling: Job? = null
    private var availability: Job? = null
    private var qualityChanges: Job? = null
    private var equalizer: DynamicsProcessing? = null
    private var musicHaptics: app.caimack.haptics.AudioHaptics? = null
    private var hapticPreferences: Job? = null
    private var normalization = 1f
    private var sleepLevel = 1f
    private var networkRecovery: Job? = null
    private var bufferingRecovery: Job? = null
    private var networkAttempts = 0
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val reduced = mutableSetOf<String>()
    private val networkNotified = mutableSetOf<String>()

    override fun onCreate() {
        super.onCreate()
        val container = (application as CaimackApp).container
        musicHaptics = app.caimack.haptics.AudioHaptics(app.caimack.haptics.AndroidAudioHapticFactory, container.haptics::reportMusicStatus)
        val data = OkHttpDataSource.Factory(container.http)
        nextTrackPreload = NextTrackPreload(this, container.streamCache, container.http) { container.connect.isRemote }
        val local = ResolvingDataSource.Factory(container.downloads.playback) { spec ->
            val id = spec.key?.takeIf { it.startsWith("sync:") }?.removePrefix("sync:")
            id?.let { container.syncStore.audio(it) }?.let(spec::withUri) ?: spec
        }
        val errors = object : DefaultLoadErrorHandlingPolicy(NETWORK_RETRIES) {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val response = info.exception as? HttpDataSource.InvalidResponseCodeException
                if (response?.responseCode == HTTP_ACCEPTED) {
                    val reason = response.headerFields.entries.firstOrNull { it.key.equals(HLS_STATUS, ignoreCase = true) }
                        ?.value?.firstOrNull()
                    return hlsRetryDelay(reason, info.errorCount) ?: C.TIME_UNSET
                }
                return if (response?.responseCode in 400..499) C.TIME_UNSET else super.getRetryDelayMsFor(info)
            }
        }

        val player = ExoPlayer.Builder(this)
            .setLoadControl(nextTrackPreload.loadControl())
            .setMediaSourceFactory(container.streamCache.playbackFactory(local, errors, container.downloads))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setHapticChannelsMuted(!container.haptics.musicEnabled.value).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        queuePlayback = QueuePlayback(player)
        signals = container.signals
        outputPlayer = player
        radioReactions = container.scope.launch(Dispatchers.Main) {
            val progressed = mutableSetOf<String>()
            var generation = -1L
            signals.reactions.collect { event ->
                val current = container.radio.state.value.generation
                if (generation != current) {
                    generation = current
                    progressed.clear()
                }
                if (container.connect.isRemote) return@collect
                if (event.endReason == "interrupted" || !RadioPolicy.reactsTo(event.type, event.listenedSeconds)) return@collect
                if (event.type == "trackPlayed" && !progressed.add(event.trackId.orEmpty())) return@collect
                if (container.radio.state.value.notes.isEmpty()) return@collect
                scheduleRadioRefresh(container, player, current)
            }
        }
        exclusive = ExclusiveSession(
            container.http,
            container.server,
            container.deviceId,
            container.deviceName,
            container.scope,
            onClaimed = { report(container, player) },
        ) { byDevice ->
            playbackLease = false
            container.connect.displaced()
            player.pause()
            val message = byDevice?.let { getString(R.string.player_playing_on, it) } ?: getString(R.string.player_playing_elsewhere)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }

        val tick = object : Runnable {
            override fun run() {
                nextTrackPreload.update(player)
                player.currentMediaItem?.let { signals.progress(it.mediaId, secondsOf(it), player.currentPosition / 1000.0) }
                if (++reportTicks % REPORT_EVERY_TICKS == 0) {
                    report(container, player)
                    save(container, player)
                }
                if (reportTicks % WIDGET_EVERY_TICKS == 0 && !container.connect.isRemote && player.isPlaying && getSystemService(PowerManager::class.java).isInteractive) {
                    NowPlayingWidget.progress(this@PlaybackService, player.currentPosition, player.duration)
                }
                ticks.postDelayed(this, TICK_MS)
            }
        }

        player.addListener(object : Player.Listener {
            private var audiobookHandoff: (() -> Unit)? = null
            private var queueEdited = false

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                    queueIds = null
                    checkpoint = null
                    queueEdited = true
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                checkpoint = null
                queueEdited = true
                showButtons(container)
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex &&
                    oldPosition.mediaItem?.mediaId == newPosition.mediaItem?.mediaId) {
                    signals.tracker.reposition(newPosition.positionMs / 1000.0)
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    queueEdited = true
                    if (!container.connect.isRemote) NowPlayingWidget.progress(this@PlaybackService, player.currentPosition, player.duration)
                }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                checkpoint = null
                queueEdited = true
                showButtons(container)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                checkpoint = null
                if (mediaItem != null) queueRestore?.cancel()
                networkRecovery?.cancel()
                bufferingRecovery?.cancel()
                networkAttempts = 0
                normalize(container, player)
                if (player.playbackState == Player.STATE_IDLE && player.playerError != null) player.prepare()
                val fallback = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                    mediaItem != null && mediaItem.mediaId == listening &&
                    listeningOffer == mediaItem.radioEntry()?.impressionId &&
                    (listeningOffer != null || signals.hasSameSession(mediaItem.mediaId))
                if (fallback) return

                val natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                signals.tracker.finish(if (natural) ListeningTracker.COMPLETED else ListeningTracker.INTERRUPTED)
                listening = null
                listeningOffer = null
                if (player.isPlaying) listen(player)
                if (player.playWhenReady) report(container, player)
                if (player.playWhenReady) continueWithRadio(container, player)
                showButtons(container)
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                equalizer?.release()
                equalizer = null
                shapeSound(audioSessionId, container.equalizer.state.value)
                musicHaptics?.update(audioSessionId, container.haptics.musicEnabled.value, player.isPlaying)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    // A book selected while this track buffers is a newer playback request.
                    audiobookHandoff = container.audiobookPlayback.prepareMusicHandoff()
                    if (player.playerError != null) player.prepare()
                } else {
                    audiobookHandoff = null
                    networkRecovery?.cancel()
                    bufferingRecovery?.cancel()
                }
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) container.sleepTimer.cancel()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                bufferingRecovery?.cancel()
                if (playbackState == Player.STATE_READY) {
                    networkRecovery?.cancel()
                    networkAttempts = 0
                }
                if (playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    networkRecovery?.cancel()
                    bufferingRecovery = container.scope.launch(Dispatchers.Main) {
                        delay(4000)
                        // The master probe already bounds retries for this buffering episode.
                        if (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
                            tryLighterStream(container, player)
                        }
                    }
                }
                if (playbackState == Player.STATE_ENDED) {
                    signals.tracker.finish(ListeningTracker.COMPLETED)
                    // Seeking back after the final item can restart without a transition.
                    listening = null
                    listeningOffer = null
                }
            }

            override fun onEvents(ignored: Player, events: Player.Events) {
                nextTrackPreload.update(player)
                if (queueEdited && events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                    signals.retainImpressions(player.radioEntries(signals).values.mapTo(hashSetOf()) { it.impressionId })
                    for (index in 0 until player.mediaItemCount) player.getMediaItemAt(index).radioEntry()?.let(signals::accept)
                }
                if (queueEdited || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    queueEdited = false
                    save(container, player)
                }
                container.connect.changed()
                if (player.mediaItemCount == 0) {
                    playbackLease = false
                    exclusive.release()
                }
                val item = player.currentMediaItem ?: run {
                    container.playbackDelivery.value = null
                    return
                }
                val adaptive = item.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8
                val offline = container.locallyAvailable(item.mediaId)
                container.playbackDelivery.value = PlaybackDelivery(
                    item.mediaId, adaptive,
                    player.audioFormat?.bitrate?.takeIf { it > 0 }?.div(1000),
                    when {
                        player.playerError != null && networkRecovery?.isActive == true -> "waiting"
                        adaptive && offline && container.settings.value.quality == ORIGINAL -> "download"
                        adaptive && item.mediaId in reduced -> "network"
                        else -> null
                    },
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                musicHaptics?.update(player.audioSessionId, container.haptics.musicEnabled.value, isPlaying)
                ticks.removeCallbacks(tick)
                if (isPlaying) {
                    audiobookHandoff?.invoke()
                    audiobookHandoff = null
                    playbackLease = true
                    failures = 0
                    listen(player)
                    signals.tracker.reposition(player.currentPosition / 1000.0)
                    continueWithRadio(container, player)
                    ticks.post(tick)
                    exclusive.hold()
                } else {
                    if (playbackLease && !container.connect.isRemote) exclusive.hold() else exclusive.release()
                    if (player.currentMediaItem?.mediaId == listening) signals.tracker.accumulate(player.currentPosition / 1000.0)
                    signals.tracker.checkpoint()
                    signals.flush()
                    save(container, player)
                    if (!player.playWhenReady) report(container, player)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val item = player.currentMediaItem ?: return
                // A failed background preparation must leave the saved track and position intact.
                if (!player.playWhenReady) return
                val offline = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                if (refreshCurrent(container, player)) return
                if (statusOf(error.cause) == UNAUTHORIZED) return
                if (offline || (statusOf(error.cause) ?: 0) >= 500 || statusOf(error.cause) in listOf(408, 429)) {
                    networkRecovery?.cancel()
                    if (networkNotified.add(item.mediaId)) {
                        Toast.makeText(this@PlaybackService, Appearance.localized(this@PlaybackService).getString(R.string.player_network_waiting), Toast.LENGTH_LONG).show()
                    }
                    networkRecovery = container.scope.launch(Dispatchers.Main) {
                        delay((1000L shl networkAttempts.coerceAtMost(5)).coerceAtMost(30_000L))
                        networkAttempts++
                        if (player.currentMediaItem?.mediaId != item.mediaId || !player.playWhenReady) return@launch
                        if (!refreshCurrent(container, player) && !tryLighterStream(container, player)) player.prepare()
                    }
                    return
                }

                if (item.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8 && fellBack.add(item.mediaId)) {
                    val index = player.currentMediaItemIndex
                    val position = player.currentPosition
                    player.replaceMediaItem(index, container.streamCache.online(item, original(container, item.mediaId), null))
                    player.seekTo(index, position)
                    player.prepare()
                    return
                }

                signals.tracker.finish(ListeningTracker.INTERRUPTED)
                listening = null
                listeningOffer = null
                if (player.hasNextMediaItem() && failures++ < MAX_SKIPS) {
                    val title = item.mediaMetadata.title?.toString().orEmpty()
                    Toast.makeText(this@PlaybackService, Appearance.localized(this@PlaybackService).getString(R.string.player_skipped_unplayable, title), Toast.LENGTH_SHORT).show()
                    player.seekToNextMediaItem()
                }
            }
        })

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                ticks.post {
                    container.scope.launch { container.flushSignals() }
                    if (playbackLease && !container.connect.isRemote) {
                        exclusive.release()
                        exclusive.hold()
                    }
                    if (player.playWhenReady && player.playerError != null) {
                        networkRecovery?.cancel()
                        networkAttempts = 0
                        if (!refreshCurrent(container, player)) player.prepare()
                    }
                }
            }
        }.also { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(it) }

        val tree = LibraryTree(this, container, onQueueJump = { index, id ->
            check(index in 0 until player.mediaItemCount && player.getMediaItemAt(index).mediaId == id) { "Playback queue changed" }
            queuePlayback.jumpTo(index)
        }, onExplicitNext = {
            if (!container.connect.isRemote && player.hasNextMediaItem()) signals.tracker.finish(ListeningTracker.SKIPPED)
        }) { resolve(container, it) }
        libraryTree = tree
        session = MediaLibrarySession.Builder(this, player, tree)
            .setBitmapLoader(
                CacheBitmapLoader(
                    DataSourceBitmapLoader.Builder(this).setDataSourceFactory(DefaultDataSource.Factory(this, data)).build(),
                ),
            )
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()

        saveWarnings = container.scope.launch(Dispatchers.Main) {
            container.queueWriter.failure.map { it != null }.distinctUntilChanged().collect { failed ->
                if (failed) Toast.makeText(this@PlaybackService, R.string.queue_save_failed, Toast.LENGTH_LONG).show()
            }
        }

        queueRestore = container.scope.launch(Dispatchers.Main) {
            container.session.state.first { it !is SessionState.Restoring }
            val owner = container.accountKey ?: return@launch
            val saved = withContext(Dispatchers.IO) { runCatching { tree.savedQueue() }.getOrNull() }
                ?: return@launch
            ensureActive()
            queueRestore = null
            if (player.mediaItemCount == 0 && container.accountKey == owner) {
                val (items, radio, modes) = saved
                radio?.let { container.radio.restore(it.restoredRadioState()) }
                player.pause()
                player.shuffleModeEnabled = modes.shuffle
                player.repeatMode = modes.repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
                player.setMediaItems(items.mediaItems, items.startIndex, items.startPositionMs)
                queuePlayback.restoreOrder(modes.originalOrder)
                // Media3 reports IDLE as STATE_NONE to the legacy car controller.
                player.prepare()
            }
        }

        heart = container.scope.launch(Dispatchers.Main) {
            container.connect.attach(
                state = { connectState(container, player) },
                execute = { command -> executeConnect(container, player, command) },
            )
            val remote = ConnectMediaPlayer(container)
            connectPlayer = remote
            connectSession = container.scope.launch(Dispatchers.Main) {
                container.connect.state.map { it.selectedId }.distinctUntilChanged().collect { selected ->
                    if (selected != null) {
                        nextTrackPreload.stop()
                        playbackLease = false
                        exclusive.release()
                        player.pause()
                        session?.setPlayer(remote)
                    } else session?.setPlayer(player)
                }
            }
            container.favorites.state.collect {
                showButtons(container)
            }
        }
        tone = container.scope.launch(Dispatchers.Main) { container.equalizer.state.collect { shapeSound(player.audioSessionId, it) } }
        hapticPreferences = container.scope.launch(Dispatchers.Main) {
            container.haptics.musicEnabled.collect { requested ->
                // Disable the old effect before changing AudioTrack attributes/session.
                musicHaptics?.update(player.audioSessionId, false, false)
                player.setAudioAttributes(player.audioAttributes.buildUpon().setHapticChannelsMuted(!requested).build(), true)
                musicHaptics?.update(player.audioSessionId, requested, player.isPlaying)
            }
        }
        sleep = container.scope.launch(Dispatchers.Main) { container.sleepTimer.state.collectLatest { fallAsleep(container, player, it) } }
        leveling = container.scope.launch(Dispatchers.Main) { container.playbackPrefs.normalizeVolume.collect { normalize(container, player) } }
        availability = container.scope.launch(Dispatchers.Main) {
            var previous = emptyMap<String, String>()
            kotlinx.coroutines.flow.combine(
                container.downloads.state, container.downloads.library.revision, container.syncStore.catalogRevision
            ) { manual, _, _ ->
                buildMap {
                    if (container.syncStore.active) container.syncStore.index.files.forEach { (id, file) -> put(id, file.fileHash) }
                    manual.forEach { (id, entry) -> if (entry.done) put(id, entry.download.request.id) }
                    container.downloads.libraryEntries().forEach { entry ->
                        if (entry.done) put(entry.track!!.id, entry.download.request.id)
                    }
                }
            }.distinctUntilChanged().map { ready ->
                val changed = buildSet {
                    ready.forEach { (id, version) -> if (previous[id] != version) add(id) }
                    previous.keys.forEach { if (it !in ready) add(it) }
                }
                previous = ready
                changed
            }.flowOn(Dispatchers.Default).collect { changed ->
                if (changed.isEmpty()) return@collect
                refreshSources(container, player, changed)
                if (player.playerError != null && player.playWhenReady && player.currentMediaItem?.mediaId in changed)
                    refreshCurrent(container, player)
            }
        }
        qualityChanges = container.scope.launch(Dispatchers.Main) {
            container.settings.map { it.quality }.distinctUntilChanged().drop(1).collect {
                nextTrackPreload.stop()
                networkRecovery?.cancel()
                bufferingRecovery?.cancel()
                fellBack.clear()
                reduced.clear()
                refreshSources(container, player)
            }
        }

        setMediaNotificationProvider(PlaybackNotificationProvider(this, container.appearance))
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        saveWarnings?.cancel()
        queueRestore?.cancel()
        (application as CaimackApp).container.connect.detach()
        connectSession?.cancel()
        connectPlayer?.release()
        radioReactions?.cancel()
        radioRefresh?.cancel()
        radioRequest?.cancel()
        heart?.cancel()
        tone?.cancel()
        hapticPreferences?.cancel()
        musicHaptics?.close()
        musicHaptics = null
        sleep?.cancel()
        leveling?.cancel()
        availability?.cancel()
        qualityChanges?.cancel()
        networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        networkCallback = null
        networkRecovery?.cancel()
        bufferingRecovery?.cancel()
        nextTrackPreload.close()
        equalizer?.release()
        equalizer = null
        ticks.removeCallbacksAndMessages(null)
        exclusive.release()
        signals.tracker.checkpoint()
        signals.tracker.discard()
        signals.flush()
        outputPlayer?.let { player ->
            if (player.mediaItemCount > 0) save((application as CaimackApp).container, player)
            if (!(application as CaimackApp).container.connect.isRemote) {
                NowPlayingWidget.show(this@PlaybackService, player.currentMediaItem?.mediaId?.let { (application as CaimackApp).container.tracks[it] }, false)
            }
            player.release()
        }
        libraryTree?.release()
        session?.release()
        outputPlayer = null
        session = null
        super.onDestroy()
    }

    private fun refreshCurrent(container: AppContainer, player: ExoPlayer): Boolean {
        val old = player.currentMediaItem ?: return false
        val next = resolve(container, old)
        if (old.localConfiguration == next.localConfiguration) return false
        // A retry can pick up a download, but must not undo the automatic
        // switch to a lighter online stream and restart the retry loop.
        if (old.mediaId in reduced && old.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8 &&
            container.streamCache.canPreload(old) && container.streamCache.canPreload(next)) return false
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        nextTrackPreload.stop()
        queuePlayback.replaceSources(index, listOf(next))
        player.seekTo(index, position)
        player.prepare()
        return true
    }

    private fun refreshSources(container: AppContainer, player: ExoPlayer, changed: Set<String>? = null) {
        val ids = idsOf(player)
        val changes = mutableListOf<MediaItem>()
        fun commit(end: Int) {
            if (changes.isEmpty()) return
            nextTrackPreload.stop()
            queuePlayback.replaceSources(end - changes.size, changes.toList())
            changes.clear()
        }
        for (index in 0 until player.mediaItemCount) {
            if (index == player.currentMediaItemIndex || (changed != null && ids[index] !in changed)) {
                commit(index)
                continue
            }
            val old = player.getMediaItemAt(index)
            val next = resolve(container, old)
            if (next.localConfiguration != old.localConfiguration) changes.add(next) else commit(index)
        }
        commit(player.mediaItemCount)
        if (changed == null) refreshCurrent(container, player)
    }

    private fun resolve(container: AppContainer, item: MediaItem): MediaItem = trimSilence(container, source(container, item))

    private suspend fun tryLighterStream(container: AppContainer, player: ExoPlayer): Boolean {
        // A LAN server can work without validated Internet access, so only test for a network.
        if (getSystemService(ConnectivityManager::class.java).activeNetwork == null) return false
        val item = player.currentMediaItem ?: return false
        if (container.settings.value.quality != ORIGINAL ||
            item.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8 ||
            container.locallyAvailable(item.mediaId) || item.mediaId in fellBack) return false
        val master = container.server.audioUrl(item.mediaId, container.tracks[item.mediaId]?.mediaVersion, NORMAL)
            ?: return false
        // Keep the original and its buffer until a compatible rendition actually exists.
        val ready = container.http.hlsMaster(master) != null
        if (!ready || player.currentMediaItem != item || !player.playWhenReady ||
            container.settings.value.quality != ORIGINAL || player.playbackState == Player.STATE_READY) return false
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        reduced.add(item.mediaId)
        player.replaceMediaItem(index, container.streamCache.online(item, master.toString().toUri(), MimeTypes.APPLICATION_M3U8))
        player.seekTo(index, position)
        player.prepare()
        Toast.makeText(this, Appearance.localized(this).getString(R.string.player_quality_reduced), Toast.LENGTH_LONG).show()
        return true
    }

    private fun source(container: AppContainer, item: MediaItem): MediaItem {
        val version = container.tracks[item.mediaId]?.mediaVersion
        val localVersion = version.takeUnless { container.libraryCache.offline.value }
        container.downloads.entry(item.mediaId)?.takeIf {
            it.done && (localVersion == null || it.track?.mediaVersion == localVersion)
        }?.download?.request?.let { request ->
            return item.buildUpon()
                .setUri(request.uri)
                .setMimeType(request.mimeType)
                .setCustomCacheKey(request.customCacheKey)
                .setStreamKeys(request.streamKeys)
                .setTag(request.id)
                .build()
        }
        container.syncStore.audio(item.mediaId, localVersion)?.let { uri ->
            return item.buildUpon().setUri(uri).setMimeType(null).setCustomCacheKey("sync:${item.mediaId}")
                .setStreamKeys(emptyList()).setTag(null).build()
        }

        val quality = container.settings.value.quality
        if (quality == ORIGINAL || item.mediaId in fellBack) {
            return container.streamCache.online(item, original(container, item.mediaId), null)
        }

        val master = container.server.audioUrl(item.mediaId, version, quality).toString()
        return container.streamCache.online(item, master.toUri(), MimeTypes.APPLICATION_M3U8)
    }

    private fun trimSilence(container: AppContainer, item: MediaItem): MediaItem {
        if (!container.playbackPrefs.smartTransitions.value) return item
        val track = container.tracks[item.mediaId] ?: return item
        val cues = track.cues ?: return item

        val start = cues.audioStart.takeIf { it >= MIN_TRIM_SECONDS && it < track.durationSeconds / 2.0 } ?: 0.0
        val end = cues.audioEnd.takeIf { track.durationSeconds - it >= MIN_TRIM_SECONDS && it > start + MIN_TRIM_SECONDS }
        if (start == 0.0 && end == null) return item

        val clipping = MediaItem.ClippingConfiguration.Builder().setStartPositionMs((start * 1000).toLong())
        end?.let { clipping.setEndPositionMs((it * 1000).toLong()) }
        return item.buildUpon().setClippingConfiguration(clipping.build()).build()
    }

    private fun normalize(container: AppContainer, player: ExoPlayer) {
        val track = player.currentMediaItem?.mediaId?.let { container.tracks[it] }
        normalization = Loudness.gain(track, container.playbackPrefs.normalizeVolume.value)
        player.volume = normalization * sleepLevel
    }

    private fun setSleepLevel(player: ExoPlayer, level: Float) {
        sleepLevel = level
        player.volume = normalization * sleepLevel
    }

    private suspend fun fallAsleep(container: AppContainer, player: ExoPlayer, timer: SleepTimerState?) {
        setSleepLevel(player, 1f)
        player.pauseAtEndOfMediaItems = timer is SleepTimerState.TrackEnd
        if (timer !is SleepTimerState.Minutes) return

        timer.fade { setSleepLevel(player, it) }
        player.pause()
        setSleepLevel(player, 1f)
        container.sleepTimer.cancel()
    }

    private fun scheduleRadioRefresh(container: AppContainer, player: ExoPlayer, generation: Long) {
        radioRefresh?.cancel()
        radioRefresh = container.scope.launch(Dispatchers.Main) {
            delay(350)
            if (container.radio.state.value.generation == generation) continueWithRadio(container, player, refresh = true)
        }
    }

    private fun continueWithRadio(container: AppContainer, player: ExoPlayer, refresh: Boolean = false) {
        val state = container.radio.state.value
        // A new queue may start on the very same song as the one it replaced.
        if (radioGeneration != state.generation) {
            radioRequest?.cancel()
            radioSeed = null
            radioGeneration = state.generation
        }
        if (state.downloadedOnly) return
        if (container.connect.isRemote || container.libraryCache.offline.value) return
        if (player.currentMediaItem?.offlineQueue == true || (container.syncStore.active && !container.sync.network.available())) return
        if (!container.radio.autoplay.value || player.repeatMode != Player.REPEAT_MODE_OFF || player.mediaItemCount == 0) return
        val queued = idsOf(player)
        val shuffled = player.shuffleModeEnabled
        val order = buildList {
            var index = player.currentMediaItemIndex
            // Use Media3's traversal order to protect history and the next item.
            addAll(0 until player.mediaItemCount)
            if (player.shuffleModeEnabled) {
                clear()
                val previous = mutableListOf<Int>()
                while (index != C.INDEX_UNSET) {
                    previous.add(index)
                    index = player.currentTimeline.getPreviousWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                }
                addAll(previous.reversed())
                index = player.currentMediaItemIndex
                while (index != C.INDEX_UNSET) {
                    index = player.currentTimeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                    if (index != C.INDEX_UNSET) add(index)
                }
            }
        }
        if (!refresh && order.size - 1 - order.indexOf(player.currentMediaItemIndex) > RADIO_PREFETCH_AT) return
        val seed = player.currentMediaItem?.mediaId ?: return
        if (!refresh && (seed == radioSeed || radioRequest?.isActive == true)) return
        if (!container.serverConfig.recommendationsEnabled.value) return
        radioRequest?.cancel()
        radioSeed = seed
        val notes = state.notes
        val retained = if (refresh) RadioPolicy.retained(order, player.currentMediaItemIndex) { index ->
            player.getMediaItemAt(index).radioEntry() != null ||
                (queued[index] in notes && PlaySources.of(queued[index]) != "queue")
        } else queued.indices.toSet()
        val excluded = RadioPolicy.exclusions(order, player.currentMediaItemIndex, retained).map { queued[it] }
        radioRequest = container.scope.launch(Dispatchers.Main) {
            val previous = order.lastOrNull { it in retained }?.let { queued[it] }
            val request = RadioRequest(seed, excluded, sessionId = state.sessionId, focus = state.focus,
                playlistId = state.playlistId, radioMode = state.mode, transitionFromTrackId = previous)
            val batch = try {
                withNetworkRetries { container.radio(request) }
            } catch (_: Exception) {
                ensureActive()
                radioSeed = null
                return@launch
            }
            ensureActive()
            val fresh = batch.tracks.map { it.track }.filter { it.id !in excluded }
            if (fresh.isEmpty()) return@launch

            withContext(Dispatchers.Main) {
                if (container.radio.state.value.generation != state.generation || container.connect.isRemote ||
                    !container.radio.autoplay.value || player.repeatMode != Player.REPEAT_MODE_OFF) return@withContext
                if (idsOf(player) != queued || player.currentMediaItem?.mediaId != seed || player.shuffleModeEnabled != shuffled) {
                    radioSeed = null
                    scheduleRadioRefresh(container, player, state.generation)
                    return@withContext
                }
                fresh.forEach { container.tracks[it.id] = it }
                if (refresh) {
                    queued.indices.reversed().filter { it !in retained }.forEach { player.removeMediaItem(it) }
                }
                container.radio.extend(batch)
                val collection = player.playbackCollection()
                val entries = batch.radioEntries()
                player.addMediaItems(fresh.map {
                    resolve(container, it.toMediaItem(container.media).withPlaybackCollection(collection).withRadioEntry(entries[it.id]))
                })
            }
        }
    }

    private fun shapeSound(audioSessionId: Int, state: EqualizerState) {
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET) return
        if (!state.enabled) {
            equalizer?.enabled = false
            return
        }

        val effect = equalizer ?: runCatching {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, EqualizerState.BANDS_HZ.size, false, 0, false, 0, false,
            ).setPreferredFrameDuration(40f).build()
            DynamicsProcessing(0, audioSessionId, config)
        }.onFailure { Log.w("Equalizer", "Cannot attach dynamics processing", it) }
            .getOrNull()?.also { equalizer = it } ?: return

        runCatching {
            effect.setInputGainAllChannelsTo(state.effectivePreampDb.toFloat())
            EqualizerState.BANDS_HZ.forEachIndexed { index, hz ->
                // DynamicsProcessing expects the upper edge of each band, not its centre.
                val upper = EqualizerState.BANDS_HZ.getOrNull(index + 1)
                    ?.let { sqrt(hz.toDouble() * it).toFloat() } ?: 24_000f
                effect.setPreEqBandAllChannelsTo(index, DynamicsProcessing.EqBand(true, upper, state.gains[index].toFloat()))
            }
            effect.enabled = true
        }.onFailure {
            runCatching { effect.enabled = false }
            Log.w("Equalizer", "Cannot update dynamics processing", it)
        }
    }

    private fun showButtons(container: AppContainer) {
        val session = session ?: return
        val player = session.player
        val strings = Appearance.localized(this)
        val track = player.currentMediaItem?.mediaId?.let { container.tracks[it] }
        val liked = track != null && container.favorites.isFavorite(track)
        val repeat = player.repeatMode
        session.setMediaButtonPreferences(
            listOf(
                CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
                    .setDisplayName(strings.getString(if (liked) R.string.menu_unlike else R.string.menu_like))
                    .setSessionCommand(SessionCommand(LibraryTree.FAVORITE, Bundle.EMPTY))
                    .setSlots(CommandButton.SLOT_OVERFLOW)
                    .build(),
                CommandButton.Builder(if (player.shuffleModeEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                    .setDisplayName(strings.getString(R.string.player_shuffle))
                    .setSessionCommand(SessionCommand(LibraryTree.SHUFFLE, Bundle.EMPTY))
                    .setSlots(CommandButton.SLOT_OVERFLOW)
                    .build(),
                CommandButton.Builder(
                    when (repeat) {
                        Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE
                        Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL
                        else -> CommandButton.ICON_REPEAT_OFF
                    },
                )
                    .setDisplayName(strings.getString(R.string.player_repeat))
                    .setSessionCommand(SessionCommand(LibraryTree.REPEAT, Bundle.EMPTY))
                    .setSlots(CommandButton.SLOT_OVERFLOW)
                    .build(),
            ),
        )
    }

    private fun listen(player: Player) {
        val item = player.currentMediaItem ?: return
        val entry = item.radioEntry()
        if (item.mediaId == listening && entry?.impressionId == listeningOffer) return
        listening = item.mediaId
        listeningOffer = entry?.impressionId
        signals.begin(item.mediaId, secondsOf(item), entry)
        signals.tracker.reposition(player.currentPosition / 1000.0)
    }

    private fun save(container: AppContainer, player: Player) {
        val owner = container.accountKey ?: return
        val saved = checkpoint?.takeIf { it.owner == owner } ?: run {
            val ids = idsOf(player)
            val tracks = ids.mapNotNull { container.tracks[it] }
            if (tracks.size != ids.size) return
            container.tracks.commit(tracks)
            SavedQueue(tracks, player.currentMediaItemIndex, player.currentPosition, player.playbackCollection(),
                radioState(container, player), owner, java.util.UUID.randomUUID().toString(),
                player.shuffleModeEnabled, player.repeatMode, queuePlayback.originalOrder(), player.currentMediaItem?.offlineQueue == true).also { checkpoint = it }
        }
        val entry = player.currentMediaItem?.radioEntry()?.let(signals.tracker::snapshot)
        container.queueWriter.submit(Checkpoint(saved, QueueProgress(saved.revision, player.currentMediaItemIndex,
            player.currentPosition, entry)))
    }

    private fun report(container: AppContainer, player: Player) {
        if (container.connect.isRemote || !container.connect.hasPeer) return
        val ids = idsOf(player)
        if (ids.isEmpty()) return
        val current = player.currentMediaItemIndex.coerceIn(0, ids.size - 1)
        val from = (current - 100).coerceAtLeast(0)

        val report = PlaybackStateReport(
            deviceId = container.deviceId,
            deviceName = container.deviceName,
            trackIds = ids.subList(from, (current + 401).coerceAtMost(ids.size)),
            index = current - from,
            positionSeconds = player.currentPosition / 1000.0,
            isPlaying = player.playWhenReady,
            shuffle = player.shuffleModeEnabled,
            repeat = when (player.repeatMode) {
                Player.REPEAT_MODE_ALL -> "all"
                Player.REPEAT_MODE_ONE -> "one"
                else -> "off"
            },
        )
        container.scope.launch { runCatching { container.api.reportPlayback(report) } }
    }

    private fun idsOf(player: Player): List<String> =
        queueIds?.takeIf { it.size == player.mediaItemCount }
            ?: (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.also { queueIds = it }

    private fun radioState(container: AppContainer, player: Player): app.caimack.api.ConnectRadio? {
        val state = container.radio.state.value
        val entries = player.radioEntries(signals)
        if (!state.active && entries.isEmpty()) return null
        return state.connectRadio().copy(mode = if (state.active) state.mode else "autoplay", entries = entries)
    }

    private fun connectState(container: AppContainer, player: Player): ConnectState {
        val ids = idsOf(player)
        // QueuePlayback maintains the timeline in visible playback order.
        val order = ids.indices.toList()
        val sleep = when (val timer = container.sleepTimer.state.value) {
            is SleepTimerState.Minutes -> ConnectSleep("minutes", timer.minutes, System.currentTimeMillis() + timer.remainingMs)
            SleepTimerState.TrackEnd -> ConnectSleep("trackEnd")
            null -> null
        }
        return ConnectState(
            trackIds = ids, index = player.currentMediaItemIndex.coerceAtLeast(0), order = order,
            positionSeconds = (player.currentPosition / 1000.0).coerceAtLeast(0.0),
            isPlaying = ids.isNotEmpty() && player.playWhenReady, buffering = player.playbackState == Player.STATE_BUFFERING,
            volume = container.player.localVolume.toDouble(), muted = container.player.localMuted,
            shuffle = player.shuffleModeEnabled, repeat = repeatOf(player.repeatMode),
            radio = radioState(container, player),
            smartTransitions = container.playbackPrefs.smartTransitions.value,
            normalizeVolume = container.playbackPrefs.normalizeVolume.value, autoplay = container.radio.autoplay.value,
            sleepTimer = sleep,
            collection = player.playbackCollection(),
        )
    }

    private suspend fun executeConnect(container: AppContainer, player: ExoPlayer, command: ConnectCommand) {
        fun checkIndex(index: Int, id: String) {
            check(index in 0 until player.mediaItemCount && player.getMediaItemAt(index).mediaId == id) { "Playback queue changed" }
        }
        fun item(track: Track): MediaItem {
            container.tracks[track.id] = track
            return resolve(container, track.toMediaItem(container.media))
        }
        container.player.requests.onCommand(command)
        when (command) {
            is ConnectCommand.PlayAudiobook -> error("Audiobook command reached the music renderer")
            is ConnectCommand.SetPlaying -> {
                check(!command.playing || player.mediaItemCount > 0) { "Playback queue is empty" }
                if (command.playing && player.playbackState == Player.STATE_IDLE) player.prepare()
                player.playWhenReady = command.playing
            }
            ConnectCommand.Next -> {
                if (player.hasNextMediaItem()) signals.tracker.finish(ListeningTracker.SKIPPED)
                player.seekToNext()
            }
            ConnectCommand.Previous -> player.seekToPrevious()
            is ConnectCommand.Seek -> player.seekTo((command.positionSeconds * 1000).toLong())
            is ConnectCommand.SetVolume -> container.player.executeLocal { container.player.setVolume(command.volume.toFloat()) }
            is ConnectCommand.SetMuted -> container.player.executeLocal { container.player.setMuted(command.muted) }
            is ConnectCommand.SetShuffle -> player.shuffleModeEnabled = command.shuffle
            is ConnectCommand.SetRepeat -> player.repeatMode = repeatModeOf(command.repeat)
            is ConnectCommand.Play -> {
                val current = container.beginPlaybackRequest()
                val tracks = container.connect.lookup(command.trackIds)
                check(current()) { "Playback selection changed" }
                container.tracks.stage(tracks)
                signals.tracker.checkpoint()
                signals.tracker.discard()
                listening = null
                listeningOffer = null
                container.radio.reset()
                PlaySources.tag(command.trackIds, command.source, command.radio?.sessionId)
                player.shuffleModeEnabled = command.shuffle
                player.repeatMode = repeatModeOf(command.repeat)
                val queue = tracks.mapIndexed { index, track ->
                    item(track).withPlaybackCollection(command.collection).withRadioEntry(command.radio?.entries?.get(index.toString()))
                }
                val (items, index) = orderedQueue(queue, command.index, command.order)
                command.radio?.let { radio ->
                    container.radio.restore(radio.restoredRadioState())
                    val ids = if (radio.playlistId == null) radio.reasons.keys else radio.reasons.keys + listOfNotNull(radio.seedTrackId)
                    PlaySources.tag(ids, PlaySources.radio(seeded = radio.seedTrackId != null, playlist = radio.playlistId != null), radio.sessionId)
                }
                player.setMediaItems(items, index, (command.positionSeconds * 1000).toLong())
                player.prepare()
                playbackLease = true
                exclusive.hold()
                player.playWhenReady = command.playing
            }
            is ConnectCommand.Enqueue -> {
                check(player.mediaItemCount < CONNECT_QUEUE_LIMIT) { "Remote queue is full" }
                val track = container.connect.lookup(listOf(command.trackId)).single()
                PlaySources.tag(listOf(track.id), "queue")
                container.signals.choice("trackAddedToQueue", track.id, track.durationSeconds)
                val at = if (command.next) (player.currentMediaItemIndex + 1).coerceAtLeast(0) else player.mediaItemCount
                player.addMediaItem(at, item(track).withPlaybackCollection(player.playbackCollection()))
            }
            is ConnectCommand.Remove -> { checkIndex(command.index, command.trackId); player.removeMediaItem(command.index) }
            is ConnectCommand.Jump -> { checkIndex(command.index, command.trackId); queuePlayback.jumpTo(command.index) }
            is ConnectCommand.Move -> {
                checkIndex(command.from, command.trackId)
                check(command.to in 0 until player.mediaItemCount)
                player.moveMediaItem(command.from, command.to)
            }
            ConnectCommand.Clear -> { container.radio.reset(); player.pause(); player.stop(); player.clearMediaItems() }
            ConnectCommand.ClearUpcoming -> player.clearUpcomingItems()
            is ConnectCommand.StartRadio -> {
                val current = container.beginPlaybackRequest()
                val seed = command.seedTrackId?.let { container.connect.lookup(listOf(it)).single() }
                val mode = if (command.seedTrackId == null) "personal" else "track"
                val batch = container.radio(RadioRequest(command.seedTrackId, emptyList(), radioMode = mode))
                check(current()) { "Playback selection changed" }
                val tracks = listOfNotNull(seed) + batch.tracks.map { it.track }.filter { it.id != seed?.id }
                check(tracks.isNotEmpty()) { "The radio is empty" }
                container.radio.start(command.seedTrackId, batch)
                val entries = batch.radioEntries() - seed?.id.orEmpty()
                player.setMediaItems(tracks.map { item(it).withRadioEntry(entries[it.id]) }, 0, 0)
                player.prepare()
                player.play()
            }
            is ConnectCommand.SetRadioFocus -> {
                container.radio.restore(container.radio.state.value.copy(focus = command.focus))
                continueWithRadio(container, player, refresh = true)
            }
            is ConnectCommand.SetCrossfade -> check(command.seconds == 0.0) { "Crossfade is not supported by this device" }
            is ConnectCommand.SetSmartTransitions -> container.playbackPrefs.setSmartTransitions(command.enabled)
            is ConnectCommand.SetNormalizeVolume -> container.playbackPrefs.setNormalizeVolume(command.enabled)
            is ConnectCommand.SetAutoplay -> container.radio.setAutoplay(command.enabled)
            is ConnectCommand.SetSleepTimer -> when {
                command.trackEnd -> container.sleepTimer.untilTrackEnd()
                command.minutes != null -> container.sleepTimer.set(command.minutes)
                else -> container.sleepTimer.cancel()
            }
        }
    }

    private fun statusOf(error: Throwable?) = (error as? HttpDataSource.InvalidResponseCodeException)?.responseCode

    private fun secondsOf(item: MediaItem) = ((item.mediaMetadata.durationMs ?: 0L) / 1000).toInt()

    private fun original(container: AppContainer, trackId: String) =
        container.server.audioUrl(trackId, container.tracks[trackId]?.mediaVersion).toString().toUri()

    companion object {
        private const val ORIGINAL = "Original"
        private const val NORMAL = "Normal"
        private const val TICK_MS = 1_000L
        private const val REPORT_EVERY_TICKS = 10
        private const val WIDGET_EVERY_TICKS = 15
        private const val RADIO_PREFETCH_AT = 2
        private const val NETWORK_RETRIES = 10
        private const val MAX_SKIPS = 3
        private const val UNAUTHORIZED = 401
        private const val MIN_TRIM_SECONDS = 0.3
    }
}
