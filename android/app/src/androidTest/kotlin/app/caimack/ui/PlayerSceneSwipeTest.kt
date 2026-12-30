// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.api.ConnectCommand
import app.caimack.api.Track
import app.caimack.playback.PlayerState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PlayerSceneSwipeTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as CaimackApp).container
    private lateinit var scene: PlayerScene
    private var state by mutableStateOf(PlayerState())
    private var jumps = 0

    private fun stateAt(index: Int, queue: List<Track> = state.queue) = PlayerState(queue = queue, index = index,
        nextIndex = (index + 1) % queue.size, previousIndex = (index - 1 + queue.size) % queue.size)

    private fun withScene(test: () -> Unit) {
        val player = container.player
        val oldRoute = player.remoteRoute
        val oldSelected = player.remoteSelected
        check(context.packageName.endsWith(".uitest"))
        val queue = listOf("blue", "red", "green").map { Track(it, it, "artist", "Artist", albumId = it, hasCover = false, durationSeconds = 200) }
        state = stateAt(0, queue)
        player.showRemote(state) { 0 }
        player.remoteSelected = { true }
        player.remoteRoute = { command ->
            if (command is ConnectCommand.Jump) {
                jumps++
                state = stateAt(command.index)
                player.showRemote(state) { 0 }
            }
            true
        }
        compose.setContent {
            CaimackTheme {
                CompositionLocalProvider(LocalContainer provides container) {
                    scene = rememberPlayerScene(state)
                    PlayerSceneLayer(scene, Modifier.fillMaxSize()) { frame ->
                        Deck(frame.state, {}, Modifier.fillMaxSize())
                    }
                }
            }
        }
        try {
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            test()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            player.remoteRoute = oldRoute
            player.remoteSelected = oldSelected
            player.showLocal()
        }
    }

    @Test fun forwardSwipeSkipsExactlyOnce() = withScene {
        val old = scene.current.key
        compose.onRoot().performTouchInput {
            down(center)
            advanceEventTime(200)
            moveBy(Offset(-width * 0.30f, 0f))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().performTouchInput { up() }
        repeat(20) {
            if (scene.current.key == old) {
                compose.mainClock.advanceTimeByFrame()
                Thread.sleep(8)
            }
        }
        compose.runOnIdle {
            assertEquals(1, jumps)
            assertEquals("1:red", scene.current.key)
        }
    }

    @Test fun cancelledSwipeKeepsCurrentTrack() = withScene {
        compose.onRoot().performTouchInput {
            down(center)
            advanceEventTime(500)
            moveBy(Offset(-width * 0.06f, 0f))
            advanceEventTime(500)
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.advanceTimeBy(400)
        compose.runOnIdle {
            assertEquals(0, jumps)
            assertEquals("0:blue", scene.current.key)
        }
    }

    @Test fun backwardsSwipeSkipsOnlyWhenCompleted() = withScene {
        compose.runOnIdle { state = stateAt(1) }
        compose.mainClock.advanceTimeBy(1200)
        assertEquals("1:red", scene.current.key)
        fun startBack(distance: Float) {
            compose.onRoot().performTouchInput {
                down(center)
                advanceEventTime(500)
                moveBy(Offset(width * distance, 0f))
                advanceEventTime(500)
            }
            compose.mainClock.advanceTimeByFrame()
        }
        startBack(0.06f)
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.advanceTimeBy(400)
        assertEquals("1:red", scene.current.key)
        assertEquals(0, jumps)
        startBack(0.30f)
        compose.onRoot().performTouchInput { up() }
        repeat(20) {
            if (scene.current.key != "0:blue") {
                compose.mainClock.advanceTimeByFrame()
                Thread.sleep(8)
            }
        }
        assertEquals("0:blue", scene.current.key)
        assertEquals(1, jumps)
    }

    @Test fun shuffleAndRadioChangesKeepThePlayingTrackAndUpdateItsNeighbours() = withScene {
        val key = scene.current.key
        val original = state.queue
        compose.runOnIdle { state = stateAt(2, listOf(original[1], original[2], original[0])) }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(key, scene.current.key)
        assertEquals(2, scene.current.state.index)
        compose.runOnIdle { state = stateAt(0, listOf(original[0], original[2])) }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(key, scene.current.key)
        assertEquals(0, scene.current.state.index)
        // The retained scene must use the new radio neighbours for its next swipe.
        compose.onRoot().performTouchInput { swipe(center, center + Offset(-width * 0.30f, 0f), 300) }
        repeat(20) {
            compose.mainClock.advanceTimeBy(80)
            Thread.sleep(8)
        }
        assertEquals("green", scene.current.state.current?.id)
        assertEquals(1, jumps)
    }

    @Test fun swipeBetweenDuplicateTracksChangesQueueIndexOnce() = withScene {
        val original = state.queue
        compose.runOnIdle { state = stateAt(2, listOf(original[0], original[1], original[0])) }
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().performTouchInput { swipe(center, center + Offset(-width * 0.30f, 0f), 300) }
        repeat(20) {
            compose.mainClock.advanceTimeBy(80)
            Thread.sleep(8)
        }
        assertEquals(0, scene.current.state.index)
        assertEquals("blue", scene.current.state.current?.id)
        assertEquals(1, jumps)
    }
}
