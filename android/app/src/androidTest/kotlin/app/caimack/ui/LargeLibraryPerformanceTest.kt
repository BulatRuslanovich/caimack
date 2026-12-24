// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.os.Debug
import android.util.Log
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.api.LibraryFolder
import app.caimack.api.LibraryItem
import app.caimack.api.Track
import app.caimack.playback.PlayerState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Compare the same build type and device. Timing is diagnostic, never a pass/fail threshold. */
class LargeLibraryPerformanceTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = (context.applicationContext as CaimackApp).container
    private fun tracks() = List(10_000) { Track("id-$it", "Song $it", "artist", "Artist", durationSeconds = 180) }

    private fun measure(label: String, timestamp: () -> Long = { compose.runOnIdle { Debug.threadCpuTimeNanos() } }, action: (Int) -> Unit) {
        repeat(5, action)
        val samples = List(15) { index ->
            val before = timestamp()
            action(index + 5)
            timestamp() - before
        }.sorted()
        Log.i("CaimackPerf", "$label UI thread CPU medianUs=${samples[7] / 1000} samplesUs=${samples.map { it / 1000 }}")
    }

    @Test fun queueMetadataAndReorder() {
        val tracks = tracks()
        val other = tracks.toMutableList().apply { this[42] = get(42).copy(title = "Updated") }
        val reordered = tracks.reversed()
        val order = QueueOrderState(tracks)
        val key = order.entries[42].key
        compose.runOnUiThread {
            measure("metadata", Debug::threadCpuTimeNanos) { i ->
                order.sync(if (i % 2 == 0) other else tracks)
            }
            assertEquals(42, order.sourceIndex(key))
            measure("reorder", Debug::threadCpuTimeNanos) { i ->
                order.sync(if (i % 2 == 0) reordered else tracks)
            }
        }
        assertEquals(42, order.sourceIndex(key))
    }

    @Test fun queueAllocations() {
        val tracks = tracks()
        val other = tracks.toMutableList().apply { this[42] = get(42).copy(title = "Updated") }
        val reordered = tracks.reversed()
        val order = QueueOrderState(tracks)
        val key = order.entries[42].key
        compose.runOnUiThread {
            // ART reports cumulative managed allocations across the process, including test overhead.
            fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
            fun measureChanges(label: String, changed: List<Track>) {
                fun roundTrip() {
                    order.sync(changed)
                    order.sync(tracks)
                }
                repeat(3) { roundTrip() }
                val before = allocated() ?: return
                repeat(10) { roundTrip() }
                val after = allocated() ?: return
                Log.i("CaimackPerf", "$label process allocatedBytesPerUpdate=${(after - before) / 20}")
            }
            measureChanges("metadata", other)
            measureChanges("reorder", reordered)
        }
        assertEquals(42, order.sourceIndex(key))
    }

    @Test fun playPauseOnLargeShuffledCollection() {
        val tracks = tracks()
        val ids = tracks.map { it.id }
        val state = PlayerState(queue = tracks.reversed(), index = 500)
        val player = container.player
        try {
            compose.runOnUiThread { player.showRemote(state) { 0L } }
            compose.setContent {
                CaimackTheme {
                    CompositionLocalProvider(LocalContainer provides container) {
                        CollectionPlayButton(ids) {}
                    }
                }
            }
            measure("playPause") { i ->
                compose.runOnUiThread { player.showRemote(state.copy(playing = i % 2 == 0)) { 0L } }
            }
            compose.onNodeWithContentDescription(context.getString(R.string.action_play)).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { player.showLocal() }
        }
    }

    @Test fun scrollLibraryFolders() {
        val date = "2026-01-01T00:00:00Z"
        val folders = List(500) { LibraryFolder("f$it", "Folder $it", createdAt = date) }
        val remote = Remote()
        remote.cache[SAVED_LIBRARY] = List(10_000) {
            LibraryItem("album", "a$it", "Album $it", folderId = folders[it % folders.size].id, savedAt = date)
        }
        val snackbar = SnackbarHostState()
        compose.setContent {
            CaimackTheme {
                CompositionLocalProvider(LocalContainer provides container, LocalRemote provides remote,
                    LocalTabVisible provides false, LocalSnackbar provides snackbar) {
                    LibraryBrowser(rememberNavController(), folders, emptyMap())
                }
            }
        }
        val grid = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        measure("folderScroll") { i -> grid.performScrollToIndex(2 + i * 20) }
        compose.onNodeWithText("Folder 380").assertIsDisplayed()
    }
}
