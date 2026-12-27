// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.R
import org.junit.Rule
import org.junit.Test

class SearchCategoriesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchCategoriesCanBeSelectedAndCleared() {
        val baseContext = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(baseContext.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("ru"))
        }
        val context = baseContext.createConfigurationContext(configuration)
        var category by mutableStateOf<SearchCategory?>(null)
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides context,
                LocalConfiguration provides configuration,
            ) {
                CaimackTheme {
                    // A narrow phone viewport makes overflow and scrolling observable.
                    Box(Modifier.width(320.dp).background(LocalPalette.current.background)) {
                        SearchCategoryFilters(category) { category = it }
                    }
                }
            }
        }
        fun node(label: Int) = compose.onNodeWithText(context.getString(label))
        fun scrollTo(label: Int): SemanticsNodeInteraction {
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(context.getString(label)))
            return node(label)
        }
        scrollTo(R.string.nav_tracks).assertIsNotSelected()
        scrollTo(R.string.nav_genres).assertIsDisplayed().performClick()
        node(R.string.nav_genres).assertIsSelected()
        node(R.string.nav_tracks).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.collection_clear_filter)).performClick()
        scrollTo(R.string.nav_tracks).assertIsNotSelected()
        scrollTo(R.string.nav_playlists).performClick()
        node(R.string.nav_playlists).assertIsSelected()
        node(R.string.nav_playlists).performClick()
        scrollTo(R.string.nav_playlists).assertIsNotSelected()
    }
}
