// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.content.res.Configuration
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.audiobooks.Audiobook
import app.caimack.audiobooks.AudiobookCatalog
import app.caimack.audiobooks.AudiobookChapter
import app.caimack.audiobooks.AudiobookProgress
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HomeActionsUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as CaimackApp).container

    @Test fun continueBookShowsTheSavedChapterAndOpensTheBook() {
        val book = Audiobook("book", "Марсианин", author = "Энди Уир", narrator = "Игорь Князев",
            durationMs = 45_200_000, chapters = listOf(
                AudiobookChapter("one", "Перелёт", 8_000_000, 0, "/one"),
                AudiobookChapter("two", "На Марсе", 37_200_000, 0, "/two"),
            ), progress = AudiobookProgress("two", 600_000, 1))
        val catalog = AudiobookCatalog(books = listOf(book), ready = true)
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
        val localized = context.createConfigurationContext(config)
        var destination: Any? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides localized, LocalConfiguration provides config,
                LocalContainer provides container, LocalNavigate provides { destination = it },
            ) {
                CaimackTheme { LazyColumn { homeAudiobook(catalog) } }
            }
        }
        compose.onNodeWithText(book.chapters[1].title, substring = true, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(book.title).performClick()
        compose.runOnIdle { assertEquals(AudiobookRoute(book.id), destination) }
    }

    @Test fun quickSettingsTileCannotBeAddedTwice() {
        compose.setContent {
            var added by remember { mutableStateOf(false) }
            CaimackTheme { QuickSettingsTile(added) { added = true } }
        }
        compose.onNodeWithText(context.getString(R.string.settings_tile_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.settings_tile_added)).assertIsNotEnabled()
    }

    @Test fun versionWarningCanBeDismissed() {
        val close = context.getString(app.caimack.R.string.server_version_dismiss)
        compose.setContent {
            var visible by remember { mutableStateOf(true) }
            CaimackTheme {
                if (visible) ServerVersionBanner("9.0.0", onDismiss = { visible = false })
            }
        }

        compose.onNodeWithContentDescription(close).assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(close).assertDoesNotExist()
    }
}
