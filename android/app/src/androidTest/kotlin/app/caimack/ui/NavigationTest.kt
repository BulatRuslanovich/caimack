// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.navigation.NavHostController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.toRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.R
import app.caimack.haptics.PlayerHaptic
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NavigationTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var nav: NavHostController

    private fun start(onHaptic: (PlayerHaptic) -> Unit = {}) {
        compose.setContent {
            CaimackTheme(dark = true) {
                nav = rememberNavController()
                Column {
                    NavHost(nav, startDestination = HomeRoute, modifier = Modifier.weight(1f)) {
                        composable<HomeRoute> { Text("home-screen", Modifier.testTag("home")) }
                        composable<SearchRoute> { entry ->
                            var query by rememberSaveable { mutableStateOf("") }
                            Column {
                                entry.toRoute<SearchRoute>().initialCategory()?.let { Text(it.name, Modifier.testTag("category")) }
                                BasicTextField(query, { query = it }, Modifier.testTag("query"))
                            }
                        }
                        composable<LibraryRoute> {
                            Column {
                                LibraryEntry(stringResource(R.string.downloads_title), null, Lucide.Download) { nav.navigate(DownloadsRoute) }
                                LibraryEntry(stringResource(R.string.nav_favorites), null, Lucide.Heart) { nav.navigate(FavoritesRoute()) }
                                Text("library-screen", Modifier.testTag("library"))
                            }
                        }
                        composable<FavoritesRoute> { Text("favorites-screen", Modifier.testTag("favorites")) }
                        composable<DownloadsRoute> { Text("downloads-screen", Modifier.testTag("downloads")) }
                        composable<SettingsRoute> { Text("settings-screen", Modifier.testTag("settings")) }
                        composable<SettingsSectionRoute> { Text("settings-detail", Modifier.testTag("settings-detail")) }
                        composable<ListeningRoute> { Text("listening-detail", Modifier.testTag("listening-detail")) }
                        composable<AlbumRoute> { Text("album-screen", Modifier.testTag("album")) }
                    }
                    CompositionLocalProvider(LocalUiHaptics provides onHaptic) { BottomBar(nav) }
                }
            }
        }
    }

    private fun tapTab(label: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(label)).performClick()
    }

    @Test
    fun switchingAndReselectingBottomTabsDoesNotTriggerHaptics() {
        val events = mutableListOf<PlayerHaptic>()
        start { events.add(it) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (label in listOf(R.string.nav_search, R.string.nav_library, R.string.nav_home)) {
            val tab = compose.onNodeWithText(context.getString(label))
            tab.performClick().assertIsSelected()
            tab.performClick().assertIsSelected()
        }
        compose.runOnIdle { assertTrue("Unexpected bottom tab haptics: $events", events.isEmpty()) }
    }

    @Test
    fun homeButtonClosesSettingsOnTheFirstTap() {
        start()
        repeat(3) {
            compose.runOnIdle { nav.navigate(SettingsRoute) }
            compose.onNodeWithTag("settings").assertIsDisplayed()
            tapTab(R.string.nav_home)
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(nav.currentDestination?.hasRoute(HomeRoute::class) == true)
                assertNull(nav.previousBackStackEntry)
            }
        }
    }

    @Test
    fun homeRestoresThePreviousDetailAndReselectionReturnsToItsRoot() {
        start()
        compose.runOnIdle { nav.navigate(AlbumRoute("album")) }
        tapTab(R.string.nav_search)
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("album").assertIsDisplayed()
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
    }

    @Test
    fun leavingSettingsPreservesSearchWithoutRestoringSettings() {
        start()
        tapTab(R.string.nav_search)
        compose.onNodeWithTag("query").performTextInput("saved search")
        compose.runOnIdle { nav.navigate(SettingsRoute) }
        tapTab(R.string.nav_library)
        compose.onNodeWithTag("library").assertIsDisplayed()
        tapTab(R.string.nav_search)
        compose.onNodeWithTag("query").assertTextEquals("saved search")
    }

    @Test
    fun returningToSearchAfterSettingsAndHomePreservesTheQuery() {
        start()
        tapTab(R.string.nav_search)
        compose.onNodeWithTag("query").performTextInput("saved search")
        compose.runOnIdle { nav.navigate(SettingsRoute) }
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
        tapTab(R.string.nav_search)
        compose.onNodeWithTag("query").assertTextEquals("saved search")
    }

    @Test
    fun reselectingSearchFromADetailReturnsToSearchAndKeepsItsSelection() {
        start()
        compose.runOnIdle { nav.navigate(SearchRoute(SearchCategory.Albums)) }
        compose.runOnIdle { nav.navigate(AlbumRoute("album")) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.nav_search)).assertIsSelected()
        tapTab(R.string.nav_search)
        compose.onNodeWithTag("query").assertIsDisplayed()
        compose.onNodeWithTag("category").assertTextEquals(SearchCategory.Albums.name)
    }

    @Test
    fun libraryShortcutsOpenFavoritesAndDownloads() {
        start()
        tapTab(R.string.nav_library)
        tapTab(R.string.nav_favorites)
        compose.onNodeWithTag("favorites").assertIsDisplayed()
        compose.runOnIdle { nav.openSection(LibraryRoute) }
        tapTab(R.string.downloads_title)
        compose.onNodeWithTag("downloads").assertIsDisplayed()
    }

    @Test
    fun libraryRestoresDetailsAndOnlyReselectionReturnsToTheOverview() {
        start()
        tapTab(R.string.nav_library)
        tapTab(R.string.nav_favorites)
        compose.onNodeWithTag("favorites").assertIsDisplayed()
        tapTab(R.string.nav_search)
        tapTab(R.string.nav_library)
        compose.onNodeWithTag("favorites").assertIsDisplayed()
        tapTab(R.string.nav_library)
        compose.onNodeWithTag("library").assertIsDisplayed()
    }

    @Test
    fun homeClosesNestedSettingsWithoutRestoringThemLater() {
        start()
        compose.runOnIdle { nav.navigate(SettingsRoute); nav.navigate(SettingsSectionRoute("equalizer")) }
        compose.onNodeWithTag("settings-detail").assertIsDisplayed()
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
        tapTab(R.string.nav_search)
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
    }

    @Test
    fun homeClosesListeningDetailsAndTheirSettingsStack() {
        start()
        compose.runOnIdle {
            nav.navigate(SettingsRoute)
            nav.navigate(ListeningRoute())
            nav.navigate(ListeningRoute("2026-11-09", "artists"))
        }
        compose.onNodeWithTag("listening-detail").assertIsDisplayed()
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.runOnIdle { assertNull(nav.previousBackStackEntry) }
        tapTab(R.string.nav_search)
        tapTab(R.string.nav_home)
        compose.onNodeWithTag("home").assertIsDisplayed()
    }
}
