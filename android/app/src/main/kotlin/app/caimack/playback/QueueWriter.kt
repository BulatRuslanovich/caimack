// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

internal fun replaceFile(target: File, write: (OutputStream) -> Unit) {
    val part = File(target.path + ".part")
    try {
        part.outputStream().use { write(it); it.fd.sync() }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        part.delete()
    }
}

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
