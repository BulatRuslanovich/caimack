// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.Track
import app.caimack.playback.PlayerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlayerSceneTest {
    @Test fun refreshingTheShuffledEntryDuringASwipeDoesNotStartAnotherTransition() {
        val track = Track("a", "Song", "artist", "Artist", durationSeconds = 120)
        val state = PlayerState(queue = listOf(track, track.copy(id = "b"), track), index = 0)
        val first = PlayerSceneFrame("0:a", state, playerBackdropSurface(null))
        val shuffled = first.copy(key = "2:a", state = state.copy(index = 2, nextIndex = 0))
        val scene = PlayerScene(first)
        val neighbours = mapOf(0 to first)
        scene.update(shuffled.key, shuffled, neighbours)
        scene.drag(first.key, -0.5f)
        scene.update(shuffled.key, shuffled, neighbours)
        assertEquals(0L, scene.revision)
        scene.commit(first.key, 0)
        scene.update(shuffled.key, shuffled, neighbours)
        assertEquals(0L, scene.revision)
        scene.update(first.key, first, emptyMap())
        assertEquals(first, scene.frames.single())
        assertFalse(scene.needsUnderlay)
    }
}
