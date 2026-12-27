// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.api.Track
import app.caimack.playback.PlayerState
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PlayerModesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fullPlayerExposesShuffleAndRepeatState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val state = PlayerState(queue = listOf(Track("theme-review", "Theme review", "artist", "Caimack", durationSeconds = 180)),
            shuffle = true, repeat = Player.REPEAT_MODE_ONE)
        compose.setContent {
            CaimackTheme {
                CompositionLocalProvider(LocalContainer provides container) { FullPlayer(state) {} }
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.player_shuffle)).assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.player_shuffle_on)))
        compose.onNodeWithContentDescription(context.getString(R.string.player_repeat)).assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.player_repeat_one)))
    }

    @Test fun modeButtonsReportSelectionAndIgnoreClicksWhenDisabled() {
        var shuffled by mutableStateOf(false)
        var repeat by mutableIntStateOf(0)
        var clicks = 0
        compose.setContent {
            CaimackTheme {
                Row {
                    PlayerModeButton(Lucide.Shuffle, "Shuffle", shuffled, if (shuffled) "On" else "Off") { shuffled = !shuffled }
                    PlayerModeButton(if (repeat == 1) Lucide.Repeat1 else Lucide.Repeat, "Repeat", repeat != 0,
                        listOf("Off", "One track", "Queue")[repeat]) { repeat = (repeat + 1) % 3 }
                    PlayerModeButton(Lucide.Shuffle, "Unavailable", true, "On", enabled = false) { clicks++ }
                }
            }
        }
        compose.onNodeWithContentDescription("Shuffle").assertIsNotSelected()
            .performClick().assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On"))
        compose.onNodeWithContentDescription("Repeat").performClick().assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "One track"))
        compose.onNodeWithContentDescription("Repeat").performClick().assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Queue"))
        compose.onNodeWithContentDescription("Repeat").performClick().assertIsNotSelected()
        compose.onNodeWithContentDescription("Shuffle").performClick().assertIsNotSelected()
        compose.onNodeWithContentDescription("Unavailable").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(0, clicks) }
    }
}
