// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.ConnectCommand

/** Reserve the user's choice on the main thread, before loading a queue. */
internal class PlaybackRequests {
    private var generation = 0L

    fun begin(): () -> Boolean {
        val expected = ++generation
        return { generation == expected }
    }

    fun invalidate() {
        generation++
    }

    fun onCommand(command: ConnectCommand) {
        when (command) {
            is ConnectCommand.Play, is ConnectCommand.PlayAudiobook, is ConnectCommand.StartRadio,
            is ConnectCommand.SetPlaying, ConnectCommand.Next, ConnectCommand.Previous,
            is ConnectCommand.Seek, is ConnectCommand.Jump, is ConnectCommand.SkipQueueTo, is ConnectCommand.Enqueue,
            is ConnectCommand.Move, is ConnectCommand.Remove, ConnectCommand.ClearUpcoming, ConnectCommand.Clear -> invalidate()
            else -> Unit
        }
    }
}
