// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@kotlinx.serialization.Serializable
internal data class QueueProgress(
    val revision: String, val index: Int, val positionMs: Long, val entry: app.caimack.api.RadioEntry? = null,
)

internal data class Checkpoint(val queue: SavedQueue, val progress: QueueProgress)

internal class QueueWriter<T : Any>(scope: CoroutineScope, write: (T) -> Unit) {
    private val pending = Channel<T>(Channel.CONFLATED)
    val failure = MutableStateFlow<IOException?>(null)

    init {
        scope.launch {
            for (request in pending) {
                var current = request
                while (true) {
                    try {
                        write(current)
                        failure.value = null
                        break
                    } catch (error: IOException) {
                        failure.value = error
                        current = withTimeoutOrNull(15_000) { pending.receive() } ?: current
                    }
                }
            }
        }
    }

    fun submit(value: T) { pending.trySend(value) }
}
