// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.R
import app.caimack.haptics.PlayerHaptic
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LibraryDownloadedFilterUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectingAndClearingCategoriesKeepsTheAnimationViewportAtFullWidth() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var kind by mutableStateOf("all")
        val events = mutableListOf<PlayerHaptic>()
        compose.setContent {
            CaimackTheme {
                CompositionLocalProvider(LocalUiHaptics provides { events.add(it) }) {
                    Box(Modifier.fillMaxWidth()) {
                        LibraryFilters(kind, false, audiobooksEnabled = true, onFilter = { kind = it }, onDownloaded = {})
                    }
                }
            }
        }
        val row = compose.onNode(hasScrollToIndexAction())
        val viewport = compose.onRoot().fetchSemanticsNode().boundsInRoot
        fun checkAnimation() {
            repeat(20) {
                compose.mainClock.advanceTimeByFrame()
                val bounds = row.fetchSemanticsNode().boundsInRoot
                assertEquals(viewport.left, bounds.left, 1f)
                assertEquals(viewport.right, bounds.right, 1f)
            }
        }
        for (category in listOf(R.string.nav_playlists, R.string.nav_audiobooks)) {
            val chip = compose.onNodeWithText(context.getString(category))
            compose.runOnIdle { events.clear() }
            row.performScrollToNode(hasText(context.getString(category)))
            compose.runOnIdle { assertTrue(events.isEmpty()) }
            compose.mainClock.autoAdvance = false
            try {
                chip.performClick()
                checkAnimation()
                compose.runOnIdle { assertEquals(listOf(PlayerHaptic.Selection), events) }
                chip.assertIsSelected().assertIsDisplayed()
                compose.onNodeWithContentDescription(context.getString(R.string.collection_clear_filter)).performClick()
                checkAnimation()
                compose.runOnIdle { assertEquals(List(2) { PlayerHaptic.Selection }, events) }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun downloadedCombinesWithCollectionTypeAndCanBeCleared() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var kind by mutableStateOf("all")
        var downloaded by mutableStateOf(false)
        compose.setContent {
            CaimackTheme {
                LibraryFilters(kind, downloaded, audiobooksEnabled = false, onFilter = { kind = it }, onDownloaded = { downloaded = it })
            }
        }
        val label = context.getString(R.string.collection_downloaded)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        val artist = compose.onNodeWithText(context.getString(R.string.nav_artists)).assertIsDisplayed()
        assertTrue("Downloaded follows the last category before selection",
            artist.fetchSemanticsNode().boundsInRoot.right < compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.left)
        compose.onNodeWithText(label).assertIsDisplayed().performClick().assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.nav_albums)).performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText(label).assertIsSelected()
        val downloadedBounds = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        val albumBounds = compose.onNodeWithText(context.getString(R.string.nav_albums)).fetchSemanticsNode().boundsInRoot
        assertTrue("Selected downloaded filter precedes the type filter", downloadedBounds.left < albumBounds.left)
        compose.runOnIdle { assertEquals("album", kind); assertTrue(downloaded) }
        compose.onNodeWithText(label).performClick().assertIsNotSelected()
        compose.runOnIdle { assertEquals("album", kind) }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.collection_clear_filter)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("all", kind); assertFalse(downloaded) }
    }
}
