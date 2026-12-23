// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.AppContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FavoriteProgress(
    val owner: String? = null,
    val collecting: Boolean = false,
    val running: Boolean = false,
    val total: Int = 0,
    val completed: Int = 0,
    val errors: Int = 0,
    val listError: Boolean = false,
    val removed: Long = 0,
    val revision: Long = 0,
    val likes: Map<String, Boolean> = emptyMap(),
)

/** Owned by the application, not by the paged screen or a saved instance bundle. */
internal class FavoriteDownloads(private val container: AppContainer) {
    private val progress = MutableStateFlow(FavoriteProgress())
    val state = progress.asStateFlow()
    private var work: Job? = null

    @Synchronized fun start() {
        val owner = container.accountKey ?: return
        fun active() = container.accountKey == owner && !container.syncStore.active
        if (!active() || work?.isCompleted == false || container.libraryCache.offline.value) return
        val downloads = container.downloads
        val command = Downloads.ManualBatch()
        val initial = FavoriteProgress(owner, collecting = true, running = true,
            removed = downloads.removed.value, likes = container.favorites.state.value)
        progress.value = initial
        val task = container.scope.launch(start = CoroutineStart.LAZY) {
            try {
                val tracks = container.api.favoriteSelection(ALL_FAVORITES, ::active)
                ensureActive()
                if (!active()) throw CancellationException()
                if (tracks.isEmpty()) {
                    progress.value = FavoriteProgress()
                    return@launch
                }
                val ids = tracks.map { it.id }
                downloads.rememberFavorites(owner, ids.toSet())
                val ready = initial.copy(collecting = false, total = tracks.size,
                    revision = downloads.favoriteRevision.value)
                progress.value = ready.copy(completed = ids.count { downloads.completed(it) != null })
                coroutineScope {
                    val posting = launch { downloads.addManual(tracks, container.settings.value, ::active, command) }
                    while (posting.isActive) {
                        delay(350)
                        if (!active()) throw CancellationException()
                        progress.value = ready.copy(completed = ids.count { downloads.completed(it) != null })
                    }
                }
                while (true) {
                    ensureActive()
                    if (!active()) throw CancellationException()
                    var done = 0
                    var errors = 0
                    for (id in ids) when {
                        downloads.completed(id) != null -> done++
                        id in command.failed || !downloads.pending(id) -> errors++
                    }
                    val running = done + errors < ids.size
                    progress.value = ready.copy(completed = done, running = running, errors = errors)
                    if (!running) break
                    delay(350)
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (cancelled is UserCancellation) downloads.cancel(command)
                    progress.value = FavoriteProgress()
                }
                throw cancelled
            } catch (_: Exception) {
                progress.value = initial.copy(collecting = false, running = false, listError = true)
            }
        }
        work = task
        // Cancellation may arrive before the dispatcher enters the try block.
        task.invokeOnCompletion { error ->
            if (error is CancellationException) synchronized(this) {
                if (work === task) progress.compareAndSet(initial, FavoriteProgress())
            }
        }
        task.start()
    }

    private class UserCancellation : CancellationException("Cancelled by user")

    @Synchronized fun cancel() { work?.cancel(UserCancellation()) }

    @Synchronized fun stop() {
        work?.cancel()
        progress.value = FavoriteProgress()
    }
}
