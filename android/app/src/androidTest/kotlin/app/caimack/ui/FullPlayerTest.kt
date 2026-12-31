// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.ui.test.swipeDown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.api.Track
import app.caimack.api.LyricLine
import app.caimack.api.Lyrics
import app.caimack.api.PlaybackCollection
import app.caimack.api.PlaylistDetail
import app.caimack.playback.PlayerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import app.caimack.R
import org.junit.Rule
import org.junit.Test

class FullPlayerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun swipeUpFromArtworkOrFooterOpensQueue() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val track = Track("swipe", "First", "a", "Artist", durationSeconds = 120)
        val queue = listOf(track, track.copy(id = "next", title = "Second"))
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container) {
                FullPlayer(PlayerState(queue = queue, nextIndex = 1)) { error("Unexpected close") }
            }
        }

        val button = compose.onNodeWithContentDescription(context.getString(R.string.queue_title))
        compose.onNodeWithTag("player-artwork-scene").performTouchInput { swipeUp() }
        button.assertIsSelected().performClick()
        compose.onNodeWithTag("full-player-controls-region").performTouchInput {
            swipe(Offset(centerX, height * .85f), Offset(centerX, top), 250)
        }
        button.assertIsSelected()
        compose.onNodeWithText("Second").assertIsDisplayed()
    }

    @Test fun timerAndTrackActionsOpenDirectlyAndUseTheLibraryTheme() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val track = Track("actions", "First", "a", "Artist", durationSeconds = 120, codec = "flac")
        val palette = paletteOf(Colorway.Plum, dark = false)
        compose.setContent {
            CaimackTheme(dark = false, colorway = Colorway.Plum) {
                CompositionLocalProvider(LocalContainer provides container) {
                    FullPlayer(PlayerState(queue = listOf(track))) {}
                }
            }
        }
        fun textColor(label: Int): androidx.compose.ui.graphics.Color {
            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(context.getString(label), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            return layout.single().layoutInput.style.color
        }

        val header = compose.onNodeWithTag("full-player-header").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag("full-player-context").fetchSemanticsNode().boundsInRoot
        assertEquals(header.center.x, title.center.x, 1f)
        compose.onNodeWithContentDescription(context.getString(R.string.sleep_title)).performClick()
        assertEquals(palette.foreground, textColor(R.string.sleep_track_end))
        compose.onNodeWithText(context.getString(R.string.sleep_track_end)).performClick()
        try {
            compose.onNodeWithContentDescription(context.getString(R.string.sleep_title)).assertIsSelected()
            compose.onNodeWithContentDescription(context.getString(R.string.menu_more)).performClick()
            assertEquals(palette.foreground, textColor(R.string.menu_play_next))
            compose.onNodeWithText(context.getString(R.string.track_info_title)).performClick()
            assertEquals(palette.muted, textColor(R.string.track_info_codec))
        } finally {
            compose.runOnIdle { container.sleepTimer.cancel() }
        }
    }

    @Test fun downwardSwipeReturnsFromQueueBeforeCollapsingPlayer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val track = Track("swipe", "First", "a", "Artist", durationSeconds = 120)
        var closed = 0
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container) {
                val queue = listOf(track, track.copy(id = "next", title = "Second"))
                FullPlayer(PlayerState(queue = queue, nextIndex = 1)) { closed++ }
            }
        }

        compose.onNodeWithText(context.getString(R.string.queue_up_next)).performClick()
        compose.onNodeWithTag("queue-list").performTouchInput { swipeDown() }
        compose.runOnIdle { assertEquals(0, closed) }
        compose.onNodeWithTag("player-artwork-scene").assertIsDisplayed().performTouchInput { swipeDown() }
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun shortQueueSwipesFollowTheFingerThenSettleWithoutChangingPanels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val tracks = List(20) { Track("id$it", "Title $it", "a", "Artist", durationSeconds = 120) }
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container, LocalPlayerMotion provides true) {
                FullPlayer(PlayerState(queue = tracks, nextIndex = 1)) { error("Unexpected close") }
            }
        }

        val artwork = compose.onNodeWithTag("player-artwork-scene")
        val list = compose.onNodeWithTag("queue-list")
        val footer = compose.onNodeWithTag("full-player-footer")
        val footerBounds = footer.fetchSemanticsNode().boundsInRoot
        val drag = with(compose.density) { 56.dp.toPx() }
        val start = artwork.fetchSemanticsNode().positionInRoot.y
        artwork.performTouchInput {
            down(center)
            moveBy(Offset(0f, -drag))
        }
        val lift = start - artwork.fetchSemanticsNode().positionInRoot.y
        assertTrue("Artwork should follow a short upward drag with resistance", lift > 0 && lift < drag)
        assertEquals(footerBounds, footer.fetchSemanticsNode().boundsInRoot)
        artwork.performTouchInput { up() }
        assertEquals(start, artwork.fetchSemanticsNode().positionInRoot.y, 0.5f)
        list.assertDoesNotExist()

        artwork.performTouchInput { swipeUp() }
        val open = list.fetchSemanticsNode().positionInRoot.y
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, drag / 2))
            moveBy(Offset(0f, drag / 2))
        }
        val pull = list.fetchSemanticsNode().positionInRoot.y - open
        assertTrue("Queue should follow a pull at the top of the list", pull > 0 && pull < drag)
        assertEquals(footerBounds, footer.fetchSemanticsNode().boundsInRoot)
        list.performTouchInput { up() }
        assertEquals(open, list.fetchSemanticsNode().positionInRoot.y, 0.5f)
        artwork.assertDoesNotExist()
    }

    @Test fun queueSlidesInFromBelowAndBackDown() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val tracks = List(30) { Track("id$it", "Title $it", "a", "Artist", durationSeconds = 120) }
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container, LocalPlayerMotion provides true) {
                FullPlayer(PlayerState(queue = tracks, index = 3, nextIndex = 4)) { error("Unexpected close") }
            }
        }

        val artwork = compose.onNodeWithTag("player-artwork-scene")
        val list = compose.onNodeWithTag("queue-list")
        fun listY() = list.fetchSemanticsNode().positionInRoot.y
        val transport = compose.onNodeWithTag("full-player-transport")
        val footer = compose.onNodeWithTag("full-player-footer")
        val fixed = footer.fetchSemanticsNode()
        val footerBounds = fixed.boundsInRoot
        val transportId = transport.fetchSemanticsNode().id
        fun transportY(): Float {
            val buttons = transport.assertIsDisplayed().fetchSemanticsNode()
            assertEquals(transportId, buttons.id)
            val bar = footer.assertIsDisplayed().fetchSemanticsNode()
            assertEquals(fixed.id, bar.id)
            assertEquals(footerBounds, bar.boundsInRoot)
            return buttons.positionInRoot.y
        }
        val start = transportY()
        compose.mainClock.autoAdvance = false
        try {
            artwork.performTouchInput { swipeUp() }
            compose.mainClock.advanceTimeBy(112)
            val entering = listY()
            val movingDown = transportY()
            compose.mainClock.advanceTimeBy(400)
            val open = listY()
            val lowered = transportY()
            assertTrue("Queue should slide up from below", entering > open)
            assertTrue("Playback buttons slide down into the freed space", start < movingDown && movingDown < lowered)
            // A single short swipe should close the queue without first scrolling to history.
            list.performTouchInput { swipe(center, center + Offset(0f, 100.dp.toPx()), 250) }
            compose.mainClock.advanceTimeBy(144)
            assertTrue("Queue should exit downwards", listY() > open)
            val movingUp = transportY()
            assertTrue("Playback buttons slide back up", start < movingUp && movingUp < lowered)
            compose.mainClock.advanceTimeBy(400)
            list.assertDoesNotExist()
            artwork.assertIsDisplayed()
            assertEquals(start, transportY(), 0f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun scrollingQueueDoesNotDismissItAndHeaderCanAlwaysCloseIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val tracks = List(60) { Track("id$it", "Title $it", "a", "Artist", durationSeconds = 120) }
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container) {
                FullPlayer(PlayerState(queue = tracks)) { error("Unexpected close") }
            }
        }

        val artwork = compose.onNodeWithTag("player-artwork-scene")
        artwork.performTouchInput { swipeUp() }
        val list = compose.onNodeWithTag("queue-list")
        list.performScrollToIndex(40)
        fun scrollPosition() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scrollPosition()
        list.performTouchInput { swipeDown(durationMillis = 450) }
        assertTrue(scrollPosition() < before)
        compose.onRoot().performTouchInput { swipe(Offset(centerX, height * .08f), center, 250) }
        artwork.assertIsDisplayed()
    }

    @Test fun queueOriginOpensTheCollectionThatStartedPlayback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val track = Track(
            id = "source-track", title = "Corner lights", albumId = "source-album",
            albumTitle = "Coastline", artistId = "artist", artistName = "Harbor Signals", durationSeconds = 200,
        )
        val state = mutableStateOf(PlayerState(queue = listOf(track), collection = PlaybackCollection("album", "source-album")))
        val playlist = PlaylistDetail(id = "source-playlist", name = "After Hours", tracks = listOf(track))
        Remote.standalone.cache["playlist:${playlist.id}"] = playlist
        var route: Any? = null

        try {
            compose.setContent {
                CaimackTheme(dark = true) {
                    CompositionLocalProvider(LocalContainer provides container, LocalNavigate provides { route = it }) {
                        FullPlayer(state.value, onClose = {})
                    }
                }
            }
            compose.onNodeWithText(context.getString(R.string.player_from_album, "Coastline")).performClick()
            compose.runOnIdle {
                assertEquals(AlbumRoute("source-album"), route)
                state.value = state.value.copy(collection = PlaybackCollection("playlist", playlist.id))
            }
            compose.onNodeWithText(context.getString(R.string.player_from_playlist, playlist.name)).performClick()
            compose.runOnIdle { assertEquals(PlaylistRoute(playlist.id), route) }
        } finally {
            Remote.standalone.cache.remove("playlist:${playlist.id}")
        }
    }

    @Test fun scrollingLyricsPausesFollowingUntilTheReturnButtonIsPressed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as CaimackApp).container
        val active = mutableIntStateOf(0)
        val lyrics = Lyrics(lines = List(50) { LyricLine(it * 1000L, "Line ${it + 1}") })

        compose.setContent {
            CaimackTheme(dark = true) {
                CompositionLocalProvider(LocalContainer provides container) {
                    TimedLyrics(lyrics, active.intValue, { active.intValue * 1000L }, {})
                }
            }
        }

        val list = compose.onNodeWithTag("timed-lyrics")
        val follow = compose.onNodeWithText(context.getString(R.string.lyrics_follow))
        fun scrollPosition() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        list.performTouchInput { swipeUp(durationMillis = 600) }
        follow.assertIsDisplayed()
        val manualPosition = scrollPosition()
        assertTrue("The lyrics moved in response to the swipe", manualPosition > 0f)
        compose.runOnIdle { active.intValue = 33 }
        assertEquals("Playback does not take over the scroll position", manualPosition, scrollPosition(), 0.01f)

        follow.performClick()
        compose.onNodeWithTag("lyrics-line-33").assertIsDisplayed().assertIsSelected()
        follow.assertDoesNotExist()
    }

    @Test
    fun touchesOnTheFullPlayerNeverReachTheScreenBehindIt() {
        val container = (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CaimackApp).container
        val track = Track(id = "track", title = "Title", artistId = "artist", artistName = "Artist", durationSeconds = 200)
        var behind = 0

        compose.setContent {
            CaimackTheme(dark = true) {
                CompositionLocalProvider(LocalContainer provides container) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().clickable { behind++ })
                        FullPlayer(PlayerState(queue = listOf(track)), onClose = {})
                    }
                }
            }
        }

        compose.onRoot().performTouchInput {
            longClick(center)
            click(center)
            click(Offset(centerX, bottom - 4f))
        }

        compose.runOnIdle { assertEquals(0, behind) }
    }
}
