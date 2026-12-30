// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import android.content.res.Configuration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.api.User
import app.caimack.session.SessionState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.Locale
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue

class SettingsDrawerUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as CaimackApp).container
    private val web = MockWebServer()
    private val user = User("drawer-test", "Виктор")
    private val originalLanguage = container.appearance.language
    private val originalLocalHttp = container.connectionPreferences.allowLocalHttp.value
    private fun label(id: Int) = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) },
    ).getString(id)

    @Before fun start() = runBlocking {
        Remote.standalone.cache.clear()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.encodedPath) {
                    "/api/auth/login", "/api/auth/me" -> Json.encodeToString(user)
                    "/api/config" -> "{\"recommendationsEnabled\":true}"
                    "/api/me/settings" -> "{\"quality\":\"Original\"}"
                    "/api/home/feed" -> "{\"blocks\":[]}"
                    "/api/playlists", "/api/playlists/public", "/api/genres" -> "[]"
                    "/api/auth/logout" -> return MockResponse.Builder().code(204).build()
                    else -> return MockResponse.Builder().code(404).build()
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        web.start()
        container.connectionPreferences.setAllowLocalHttp(true)
        check(container.session.login(web.url("/").toString(), user.username, "fixture") == null)
    }

    @After fun stop() {
        container.player.stop()
        container.appearance.setLanguage(originalLanguage)
        runBlocking { container.session.logout() }
        container.connectionPreferences.setAllowLocalHttp(originalLocalHttp)
        Remote.standalone.cache.clear()
        web.close()
    }

    @Test
    fun openingSettingsPreservesTheCurrentSearch() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).performTextInput("ab")
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).performImeAction()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.settings_playback_intro)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.settings_playback)).performClick()
        compose.onNodeWithText(label(R.string.settings_quality)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.settings_close)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).assertTextContains("ab")

        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription(label(R.string.settings_close)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).assertTextContains("ab")
    }

    @Test
    fun swipesFollowTabOrderAndKeepTheSearchWhenOpeningAndClosingSettings() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        fun tab(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction() and isSelected())
        val viewport = compose.onRoot()
        fun swipePage(left: Boolean) = viewport.performTouchInput {
            val start = if (left) 0.78f else 0.22f
            swipe(Offset(width * start, centerY), Offset(width * (1f - start), centerY), 320)
        }
        tab(R.string.nav_home).assertIsDisplayed()
        swipePage(true)
        tab(R.string.nav_search).assertIsDisplayed()
        val search = compose.onNodeWithContentDescription(label(R.string.search_placeholder))
        search.performTextInput("ab")
        search.performImeAction()
        swipePage(true)
        tab(R.string.nav_library).assertIsDisplayed()
        swipePage(true)
        tab(R.string.nav_library).assertIsDisplayed()
        swipePage(false)
        search.assertTextContains("ab")
        swipePage(false)
        tab(R.string.nav_home).assertIsDisplayed()
        swipePage(false)
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        swipePage(true)
        tab(R.string.nav_home).assertIsDisplayed()
        swipePage(true)
        search.assertTextContains("ab")
    }

    @Test
    fun hiddenSearchDoesNotHandleBackAndSurvivesRecreation() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        fun tab(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction())
        val search = compose.onNodeWithContentDescription(label(R.string.search_placeholder))
        tab(R.string.nav_search).performClick()
        search.performTextInput("ab")
        search.performImeAction()
        tab(R.string.nav_library).performClick()
        search.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        tab(R.string.nav_home).assertIsSelected()
        compose.activityRule.scenario.recreate()
        tab(R.string.nav_home).assertIsSelected()
        tab(R.string.nav_search).performClick()
        search.assertTextContains("ab")
    }

    @Test
    fun horizontalFiltersAndSearchFieldKeepTheirGestures() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val searchTab = compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction())
        searchTab.performClick()
        val rowY = compose.onNodeWithText(label(R.string.nav_tracks)).fetchSemanticsNode().boundsInRoot.center.y
        val root = compose.onRoot()
        fun scrollRow(left: Boolean) = root.performTouchInput {
            val start = if (left) 0.8f else 0.2f
            swipe(Offset(width * start, rowY), Offset(width * (1f - start), rowY), 300)
        }
        scrollRow(false) // Already at the beginning of the row.
        searchTab.assertIsSelected()
        scrollRow(true)
        searchTab.assertIsSelected()
        val field = compose.onNodeWithContentDescription(label(R.string.search_placeholder))
        field.performTextInput("music")
        field.performTouchInput { swipeLeft() }
        searchTab.assertIsSelected()
        field.assertTextContains("music")
    }

    @Test
    fun detailSwipesStayLocalWhileBottomBarRestoresEachTab() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithContentDescription(label(R.string.downloads_title)).performClick()
        val back = compose.onNodeWithContentDescription(label(R.string.nav_back))
        back.assertIsDisplayed()
        val root = compose.onRoot()
        root.performTouchInput { swipeLeft() }
        back.assertIsDisplayed()
        val barY = compose.onNode(hasText(label(R.string.nav_home)) and hasClickAction())
            .fetchSemanticsNode().boundsInRoot.center.y
        root.performTouchInput { swipe(Offset(width * 0.75f, barY), Offset(width * 0.22f, barY), 350) }
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).assertIsSelected()
        root.performTouchInput { swipe(Offset(width * 0.22f, barY), Offset(width * 0.75f, barY), 350) }
        back.assertIsDisplayed()
    }

    @Test
    fun aBriefFlingCanChangeTabsButLongPressAndTwoFingersCannot() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val root = compose.onRoot()
        val home = compose.onNode(hasText(label(R.string.nav_home)) and hasClickAction())
        root.performTouchInput {
            down(Offset(width * 0.8f, centerY))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 20)
            moveBy(Offset(-width * 0.55f, 0f))
            up()
        }
        home.assertIsSelected()
        root.performTouchInput {
            down(0, Offset(width * 0.8f, centerY))
            moveBy(0, Offset(-width * 0.4f, 0f))
            down(1, Offset(width * 0.6f, centerY))
            up(1)
            up(0)
        }
        home.assertIsSelected()
        root.performTouchInput { swipe(center, center + Offset(-width * 0.18f, 0f), 60) }
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).assertIsSelected()
    }

    @Test
    fun abortedDrawerSwipesDoNotNavigate() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val viewport = compose.onRoot()
        val home = compose.onNode(hasText(label(R.string.nav_home)) and hasClickAction())
        home.assertIsSelected()
        viewport.performTouchInput {
            swipe(center, center + Offset(-width * 0.09f, 0f), 400)
            swipe(center, center + Offset(-width * 0.28f, height * 0.24f), 300)
        }
        home.assertIsSelected()
        viewport.performTouchInput {
            down(Offset(width * 0.15f, centerY))
            moveBy(Offset(width * 0.48f, 0f))
        }
        val menu = compose.onNodeWithContentDescription(label(R.string.settings_search))
        viewport.performTouchInput { cancel() }
        menu.assertDoesNotExist()
        home.assertIsSelected()
        viewport.performTouchInput {
            down(Offset(width * 0.16f, centerY))
            moveBy(Offset(width * 0.55f, 0f))
            moveBy(Offset(-width * 0.52f, 0f))
            up()
        }
        menu.assertDoesNotExist()
        home.assertIsSelected()
    }

    @Test
    fun settingsDrawerClosesWithOutsideTapAndLeftSwipe() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        compose.onRoot().performTouchInput { click(Offset(width * 0.96f, height * 0.5f)) }
        compose.onNodeWithContentDescription(label(R.string.settings_close)).assertDoesNotExist()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onRoot().performTouchInput { swipeRight() }
        compose.onNodeWithContentDescription(label(R.string.settings_close)).assertIsDisplayed()
        compose.onRoot().performTouchInput { swipe(Offset(width * 0.8f, height * 0.5f), Offset(width * 0.05f, height * 0.5f), 300) }
        compose.onNodeWithContentDescription(label(R.string.settings_close)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.nav_home)).assertIsDisplayed()
    }

    @Test
    fun signingOutFromSettingsStopsPlayback() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.settings_playback)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.sign_out)).performClick()
        compose.waitUntil(5_000) { container.session.state.value is SessionState.SignedOut }
        assertTrue("Signing out must stop playback", container.player.state.value.current == null)
    }

    @Test
    fun settingsDrawerSearchSurvivesRecreationAndLogoutStaysVisible() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("тёмная")
        compose.onNodeWithText(label(R.string.settings_playback)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.settings_appearance)).assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).assertTextContains("тёмная")
        compose.onNodeWithText(label(R.string.sign_out)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.search_clear)).performClick()
        compose.onNodeWithText(label(R.string.settings_playback)).assertIsDisplayed()
    }

}
