// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import app.caimack.api.CatalogRead
import app.caimack.api.PlaylistDetail
import app.caimack.api.YearRecap
import app.caimack.api.withNetworkRetries
import app.caimack.storage.sha256
import app.caimack.widget.NowPlayingWidget
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

internal class YearEdition(val account: String, val data: YearRecap) {
    val invitation = data.story?.let { "year-${it.year}-${sha256(account)}" }
    val artwork = buildList {
        data.playlists.filter { it.hasCover }.forEach { add("api/playlists/${it.id}/cover") }
        data.story?.let { story ->
            val tracks = listOfNotNull(story.firstTrack, story.topArtists.firstOrNull()?.topTrack) + story.topTracks.map { it.track }
            tracks.filter { it.hasCover }.forEach {
                add(if (it.albumId == null) "api/tracks/${it.id}/cover" else "api/albums/${it.albumId}/cover")
            }
            story.topAlbums.filter { it.album.hasCover }.forEach { add("api/albums/${it.album.id}/cover") }
            story.topArtists.firstOrNull()?.artist?.takeIf { it.hasImage }?.let { add("api/artists/${it.id}/image") }
        }
    }.distinct()
}

/** The cached story follows the server's December–January window. Mixes stay in the archive. */
internal fun YearRecap.inSeason(today: LocalDate): YearRecap {
    val year = when (today.monthValue) {
        12 -> today.year
        1 -> today.year - 1
        else -> null
    }
    return if (story == null || story.year == year) this else copy(story = null)
}

internal class YearRecaps(context: Context, private val container: AppContainer) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences(NowPlayingWidget.PREFERENCES, Context.MODE_PRIVATE)
    private val updates = Channel<Unit>(Channel.CONFLATED)
    val edition = MutableStateFlow<YearEdition?>(null)
    val open = MutableStateFlow<String?>(null)

    fun start() = container.scope.launch {
        combine(container.session.state, container.server.url, container.libraryCache.offline) { _, _, offline ->
            container.accountKey to offline
        }.distinctUntilChanged().collectLatest { (account, offline) ->
            if (edition.value != null && edition.value?.account != account) {
                edition.value = null
                open.value = null
                NowPlayingWidget.refresh(app)
            }
            if (account == null) return@collectLatest
            if (edition.value == null) {
                container.downloadedCatalog.yearRecap()?.let { cached ->
                    if (account == container.accountKey) publish(YearEdition(account, cached.inSeason(LocalDate.now())))
                }
            }
            if (offline) return@collectLatest
            refresh()
            var nextCheck = 0L
            for (event in updates) {
                if (SystemClock.elapsedRealtime() < nextCheck) continue
                val data = try {
                    withNetworkRetries { container.api.yearRecap() }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    continue
                }
                if (account != container.accountKey) return@collectLatest
                val loaded = YearEdition(account, data)
                publish(loaded)
                nextCheck = SystemClock.elapsedRealtime() + 600_000L
                prepareOffline(loaded)
            }
        }
    }

    private fun publish(loaded: YearEdition) {
        if (open.value != HOME && open.value != loaded.invitation) open.value = null
        edition.value = loaded
        NowPlayingWidget.refresh(app)
    }

    private suspend fun prepareOffline(loaded: YearEdition) {
        val catalog = container.downloadedCatalog
        try {
            catalog.remember(loaded.data, loaded.account)
        } catch (_: IOException) {
            return
        }
        // Keep the full ordered membership, independently of saved items and local audio.
        for (mix in loaded.data.playlists) {
            if (loaded.account != container.accountKey) return
            if (catalog.playlist(mix.id)?.tracks?.size == mix.trackCount) continue
            try {
                catalog.remember(playlist(mix.id), loaded.account)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A failed archive request must not discard the story or other mixes.
            }
        }
        if (loaded.account != container.accountKey) return
        try {
            catalog.cacheArtwork(loaded.artwork, container.http)
        } catch (_: IOException) {
            // The online view is still usable if the device is out of space.
        }
    }

    fun refresh() { updates.trySend(Unit) }

    // The server can have created this mix just after the last offline catalog snapshot.
    suspend fun playlist(id: String): PlaylistDetail = try {
        container.api.playlist(id)
    } catch (missing: HttpException) {
        if (missing.code() != 404 || !container.syncStore.active ||
            edition.value?.data?.playlists?.none { it.id == id } != false) throw missing
        if (container.libraryCache.offline.value) {
            withContext(Dispatchers.IO) { container.downloadedCatalog.playlist(id) } ?: throw missing
        } else container.api.playlist(id, CatalogRead.NetworkOnly)
    }

    fun invitation(): YearEdition? = edition.value?.takeIf { current ->
        current.account == container.accountKey && current.invitation?.let { !preferences.getBoolean(it, false) } == true
    }

    fun displayed(key: String) {
        if (key == HOME || key != invitation()?.invitation) return
        preferences.edit { putBoolean(key, true) }
        NowPlayingWidget.refresh(app)
    }

    companion object {
        const val HOME = "home"
        const val WIDGET_ACTION = "app.caimack.OPEN_YEAR"
        const val INVITATION = "year_invitation"
    }
}
