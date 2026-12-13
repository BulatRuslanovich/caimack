// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.sync

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class ActivityWriter(
    scope: CoroutineScope,
    private val persist: (PlaybackSync.Owner, List<SyncAction>) -> Unit,
) {
    private data class Event(val owner: PlaybackSync.Owner?, val action: SyncAction?, val barrier: CompletableDeferred<Unit>? = null)
    private val inbox = Channel<Event>(1024)

    init {
        scope.launch {
            for (first in inbox) {
                val batch = mutableListOf(first)
                while (batch.size < 64 && batch.last().barrier == null) {
                    batch += inbox.tryReceive().getOrNull() ?: break
                }
                for ((owner, events) in batch.groupBy { it.owner }) {
                    if (owner == null) continue
                    val actions = events.mapNotNull { it.action }
                    while (true) {
                        try {
                            persist(owner, actions)
                            break
                        } catch (error: IOException) {
                            android.util.Log.w("ActivityWriter", "Retrying playback journal", error)
                            delay(5_000)
                        }
                    }
                }
                batch.last().barrier?.complete(Unit)
            }
        }
    }

    fun offer(owner: PlaybackSync.Owner, action: SyncAction) {
        if (inbox.trySend(Event(owner, action)).isFailure)
            android.util.Log.e("ActivityWriter", "Playback journal full, dropped " + action.kind)
    }

    suspend fun drain() {
        val barrier = CompletableDeferred<Unit>()
        inbox.send(Event(null, null, barrier))
        barrier.await()
    }
}
