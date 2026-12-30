// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import app.caimack.api.ConnectCommand
import org.junit.Assert.*
import org.junit.Test

class PlaybackRequestsTest {
    private val requests = PlaybackRequests()

    @Test fun onlyTheLastChoiceCanStartEvenIfItFailsBeforeTheFirstResponseArrives() {
        val trackRadio = requests.begin()
        val playlistRadio = requests.begin()
        val personalRadio = requests.begin()
        assertTrue(personalRadio())
        assertFalse(playlistRadio())
        assertFalse(trackRadio())
    }

    @Test fun transportAndQueueChangesSupersedePendingStarts() {
        for (command in listOf(
            ConnectCommand.Play(listOf("album"), 0, 0.0, true, false, "off"),
            ConnectCommand.PlayAudiobook("book", "chapter", 0, true),
            ConnectCommand.StartRadio("seed"), ConnectCommand.SetPlaying(false), ConnectCommand.SetPlaying(true),
            ConnectCommand.Next, ConnectCommand.Previous, ConnectCommand.Seek(2.0), ConnectCommand.Jump(1, "id"),
            ConnectCommand.Enqueue("id", true), ConnectCommand.Move(1, 0, "id"), ConnectCommand.Remove(0, "id"),
            ConnectCommand.Clear, ConnectCommand.ClearUpcoming,
        )) {
            val current = requests.begin()
            requests.onCommand(command)
            assertFalse(command.toString(), current())
        }
    }

    @Test fun adjustingSettingsWhileWaitingKeepsTheRequest() {
        val current = requests.begin()
        requests.onCommand(ConnectCommand.SetShuffle(true))
        requests.onCommand(ConnectCommand.SetRepeat("all"))
        requests.onCommand(ConnectCommand.SetVolume(0.5))
        requests.onCommand(ConnectCommand.SetMuted(false))
        assertTrue(current())
    }
}
