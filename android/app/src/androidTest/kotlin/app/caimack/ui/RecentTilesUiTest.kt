// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.api.Album
import app.caimack.api.HomeBlock
import app.caimack.api.Playlist
import app.caimack.api.Track
import app.caimack.playback.PlayerState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RecentTilesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun historyLimitsItemsAndTracksCurrentPlayback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val states = container.player.state as MutableStateFlow<PlayerState>
        val previous = states.value
        val album = Album("album", "Album title", "a", "Album artist")
        val tracks = (1..4).map { Track("t$it", "Recording $it", "b", "Track artist", durationSeconds = 60) }
        val playlist = Playlist("p", "Own playlist")
        val history = HomeBlock("quick", "quickTiles", "QuickTiles", "Quick", albums = listOf(album),
            tracks = tracks, playlists = listOf(playlist))
        var block by mutableStateOf(history)
        val glyph = compose.onNodeWithContentDescription(context.getString(R.string.player_now_playing), useUnmergedTree = true)
        try {
            states.value = PlayerState(queue = listOf(tracks.first().copy(id = "album-track", albumId = album.id)), playing = true)
            compose.setContent {
                CompositionLocalProvider(LocalContainer provides container, LocalDensity provides Density(1f)) {
                    CaimackTheme(dark = true) {
                        QuickTiles(block, rememberNavController())
                    }
                }
            }
            compose.onNodeWithText(tracks[2].title).assertIsDisplayed()
            compose.onNodeWithText(tracks[3].title).assertDoesNotExist()
            compose.onNodeWithText(playlist.name).assertDoesNotExist()

            // The album can be sounding even when its own collection was never opened.
            compose.onNodeWithText(album.title, useUnmergedTree = true).assertIsDisplayed()
            glyph.assertIsDisplayed()

            compose.runOnIdle {
                states.value = PlayerState(queue = tracks, index = 2, playing = true)
            }
            compose.onNodeWithText(tracks[2].title).assertIsDisplayed()
            glyph.assertIsDisplayed()
            compose.runOnIdle { states.value = states.value.copy(playing = false) }
            glyph.assertDoesNotExist()
            compose.runOnIdle { block = history.copy(albums = emptyList(), tracks = emptyList()) }
            compose.onNodeWithText(context.getString(R.string.home_quick_picks)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.action_see_all)).assertDoesNotExist()
        } finally {
            compose.runOnIdle { states.value = previous }
        }
    }
}
