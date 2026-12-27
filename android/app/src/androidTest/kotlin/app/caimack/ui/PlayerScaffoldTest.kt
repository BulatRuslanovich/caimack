// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PlayerScaffoldTest {
    @get:Rule val compose = createComposeRule()

    private var tallPlayer by mutableStateOf(false)
    private var playerClicks = 0
    private var rowClicks = 0

    private fun start() {
        compose.setContent {
            CaimackTheme {
                PlayerScaffold(
                    modifier = Modifier.size(width = 320.dp, height = 480.dp).testTag("scaffold"),
                    topBar = { Box(Modifier.fillMaxWidth().height(40.dp).testTag("header")) },
                    bottomBar = {
                        // Include space for system navigation as well as the app's tabs.
                        Box(Modifier.fillMaxWidth().height(72.dp).testTag("navigation"))
                    },
                    miniPlayer = {
                        Box(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp)
                                .musicSurface(LocalPalette.current)
                                .height(if (tallPlayer) 110.dp else 72.dp)
                                .testTag("player")
                                .clickable { playerClicks++ },
                        )
                    },
                ) { padding ->
                    LazyColumn(
                        Modifier.padding(padding).fillMaxSize().testTag("list"),
                        contentPadding = playerContentPadding(bottom = 16.dp),
                    ) {
                        items(30) { index ->
                            Box(Modifier.fillMaxWidth().height(48.dp).testTag("row-$index").clickable { rowClicks++ })
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun clickingThePlayerDoesNotClickTheUnderlyingRow() {
        start()
        compose.onNodeWithTag("player").performClick()
        compose.runOnIdle { assertEquals(1, playerClicks); assertEquals(0, rowClicks) }
    }

    @Test fun lastRowRemainsClickableWhenPlayerHeightChanges() {
        start()
        for (tall in listOf(false, true)) {
            compose.runOnIdle { tallPlayer = tall }
            compose.onNodeWithTag("list").performScrollToIndex(29)
            compose.onNodeWithTag("row-29").assertIsDisplayed()
            compose.onNodeWithTag("row-29").performTouchInput { click() }
        }
        compose.runOnIdle { assertEquals(2, rowClicks); assertEquals(0, playerClicks) }
    }
}
