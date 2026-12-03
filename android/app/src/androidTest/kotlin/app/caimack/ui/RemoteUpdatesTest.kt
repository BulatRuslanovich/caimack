// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Rule
import org.junit.Test

class RemoteUpdatesTest {
    @get:Rule
    val compose = createComposeRule()
    private val key = "live-update-${System.nanoTime()}"

    @After
    fun clear() { Remote.standalone.cache.remove(key) }

    @Test
    fun completedEditsUpdateTheScreenAndTakePrecedenceOverAnOlderRead() {
        val response = CompletableDeferred<String>()
        Remote.standalone.cache[key] = "original"
        compose.setContent {
            CaimackTheme(dark = true) { Load(key, { response.await() }) { Text(it) } }
        }
        compose.onNodeWithText("original").assertIsDisplayed()
        compose.runOnIdle { Remote.standalone.update(key, "edited") }
        compose.onNodeWithText("edited").assertIsDisplayed()
        compose.runOnIdle { response.complete("stale response") }
        compose.onNodeWithText("edited").assertIsDisplayed()
        compose.onNodeWithText("stale response").assertDoesNotExist()
    }

    @Test
    fun aCacheEvictionDoesNotDiscardAFreshResponse() {
        val response = CompletableDeferred<String>()
        Remote.standalone.cache[key] = "original"
        compose.setContent {
            CaimackTheme(dark = true) { Load(key, { response.await() }) { Text(it) } }
        }
        compose.onNodeWithText("original").assertIsDisplayed()
        compose.runOnIdle { Remote.standalone.cache.remove(key); response.complete("fresh response") }
        compose.onNodeWithText("fresh response").assertIsDisplayed()
    }

    @Test
    fun switchingAccountsDoesNotShowOldCachedContentOrUpdates() {
        val first = Remote().apply { update(key, "first account") }
        val second = Remote()
        val active = mutableStateOf(first)
        val response = CompletableDeferred<String>()
        compose.setContent {
            CompositionLocalProvider(LocalRemote provides active.value) {
                CaimackTheme { Load(key, { response.await() }) { Text(it) } }
            }
        }
        compose.onNodeWithText("first account").assertIsDisplayed()
        compose.runOnIdle { active.value = second }
        compose.onNodeWithText("first account").assertDoesNotExist()
        compose.runOnIdle { first.update(key, "late update"); response.complete("second account") }
        compose.onNodeWithText("second account").assertIsDisplayed()
        compose.onNodeWithText("late update").assertDoesNotExist()
    }
}
