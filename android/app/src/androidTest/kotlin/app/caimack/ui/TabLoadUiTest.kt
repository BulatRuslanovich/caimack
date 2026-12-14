// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.util.LruCache
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test

class TabLoadUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun returningToLocalTabShowsPreviousResultWhileRefreshing() {
        var visible by mutableStateOf(true)
        var cache by mutableStateOf(LruCache<String, Any>(5))
        var result = CompletableDeferred<String>()
        compose.setContent {
            CompositionLocalProvider(LocalOfflineLibrary provides true, LocalTabResults provides cache) {
                if (visible) Load("genres", { result.await() }, tabContent = true, loading = { Text("Loading") }) {
                    Text(it)
                }
            }
        }
        compose.runOnIdle { result.complete("First") }
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
        compose.runOnIdle { result = CompletableDeferred(); visible = true }
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.onNodeWithText("Loading").assertDoesNotExist()
        compose.runOnIdle { result.complete("Updated") }
        compose.onNodeWithText("Updated").assertIsDisplayed()
        compose.runOnIdle { result = CompletableDeferred(); cache = LruCache(5) }
        compose.onNodeWithText("Loading").assertIsDisplayed()
        compose.onNodeWithText("Updated").assertDoesNotExist()
    }
}
