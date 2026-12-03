// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.R
import app.caimack.api.Paged
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CatalogPagingUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedNextPageKeepsRowsAndWaitsForExplicitRetry() {
        val requests = mutableListOf<Int>()
        val secondPage = CompletableDeferred<Paged<String>>()
        val firstItems = listOf("First", "Second")
        val nextItems = listOf("Third", "Fourth")
        val showHeader = mutableStateOf(false)
        compose.setContent {
            CaimackTheme {
                val pager = rememberPager("paging-test") { page ->
                    requests += page
                    when (requests.size) {
                        1 -> Paged(firstItems, 4, page, 2)
                        2 -> secondPage.await()
                        else -> Paged(nextItems, 4, page, 2)
                    }
                }
                PagedColumn(pager, "Empty", header = {
                    if (showHeader.value) item { Text("Header") }
                }) { _, name -> Text(name) }
            }
        }
        compose.runOnIdle {
            assertEquals(listOf(1, 2), requests)
            secondPage.completeExceptionally(IllegalStateException("Fixture failure"))
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val retry = compose.onNodeWithText(context.getString(R.string.action_try_again))
        retry.assertIsDisplayed()
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.runOnIdle { showHeader.value = true }
        compose.onNodeWithText("Header").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(1, 2), requests) }
        retry.performClick()
        compose.onNodeWithText("Third").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(1, 2, 2), requests) }
    }
}
