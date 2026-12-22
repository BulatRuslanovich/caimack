// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.os.Build
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.api.Paged
import app.caimack.api.Track
import app.caimack.api.UserSettings
import app.caimack.playback.PlaybackPrefs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import mockwebserver3.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class FavoriteDownloadsUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as CaimackApp).container

    @Test fun limitIsDisabledUntilEnabledAndSurvivesReopening() {
        check(context.packageName.endsWith(".uitest"))
        val prefs = container.playbackPrefs
        val old = prefs.autoDownloads.value
        val previous = prefs.favoritesLimit.value
        try {
            prefs.setAutoDownloads(false)
            prefs.setFavoritesLimit(100)
            compose.setContent {
                CaimackTheme(dark = true) {
                    CompositionLocalProvider(LocalContainer provides container) { SettingsScreen(SettingsCategory.Downloads) }
                }
            }
            val label = context.getString(R.string.favorite_limit)
            compose.onNodeWithContentDescription(label).assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.settings_auto_downloads)).performClick()
            compose.onNodeWithContentDescription(label).assertIsEnabled().performClick()
            compose.onNodeWithText("500").performClick()
            prefs.setAutoDownloads(false)
            assertEquals(500, PlaybackPrefs(context).favoritesLimit.value)
            assertTrue(SettingKey.Downloads in matchingSettings(label, context.resources))
        } finally {
            prefs.setFavoritesLimit(previous)
            prefs.setAutoDownloads(old)
        }
    }

    @Test fun downloadAllCollectsBeforeQueueingAndDoesNotAffectOtherScreens() {
        check(context.packageName.endsWith(".uitest"))
        val songs = (1..3).map { Track("fav-$it", "Song $it", "artist", "Artist", durationSeconds = 2, isFavorite = true) }
        val mp3 = instrumentation.context.assets.open("sync/tone.mp3").use { it.readBytes() }
        val requests = CopyOnWriteArrayList<Int>()
        val transfers = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val web = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.url
                    val response = MockResponse.Builder()
                    when (url.encodedPath) {
                        "/api/auth/login", "/api/auth/me" -> response.body("""{"id":"favorite-owner","username":"tester"}""")
                        "/api/favorites", "/api/history/recent", "/api/tracks" -> {
                            val page = url.queryParameter("page")?.toInt() ?: 1
                            val batch = url.queryParameter("pageSize") == "200"
                            if (batch) {
                                requests.add(page)
                                if (page == 2) gate.await(15, TimeUnit.SECONDS)
                            }
                            val size = if (batch) 2 else 50
                            response.body(container.json.encodeToString(Paged(songs.drop((page-1)*size).take(size), songs.size, page, size)))
                        }
                        else -> if (url.encodedPath.endsWith("/stream")) {
                            transfers.add(url.encodedPath)
                            return response.addHeader("Content-Type","audio/mpeg").body(Buffer().write(mp3)).build()
                        } else return response.code(204).build()
                    }
                    return response.addHeader("Content-Type","application/json").build()
                }
            }
            start()
        }
        val oldSettings = container.settings.value
        val oldHttp = container.connectionPreferences.allowLocalHttp.value
        val previous = container.server.url.value
        val label = context.getString(R.string.favorite_download_all)
        var page by mutableIntStateOf(0)
        try {
            if (Build.VERSION.SDK_INT >= 37) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
            if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
            container.connectionPreferences.setAllowLocalHttp(true)
            runBlocking { assertNull(container.session.login(web.url("/").toString(), "tester", "pw")) }
            container.settings.value = UserSettings(quality = "Original")
            compose.setContent {
                CaimackTheme(dark = true) {
                    CompositionLocalProvider(LocalContainer provides container, LocalSnackbar provides remember { SnackbarHostState() }) {
                        when (page) {
                            0 -> FavoritesScreen { _, _ -> fail() }
                            1 -> RecentScreen { _, _ -> fail() }
                            2 -> TracksScreen("") { _, _ -> fail() }
                        }
                    }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(requests.isEmpty())
            compose.onNodeWithContentDescription(label).performClick()
            compose.waitUntil(10_000) { requests.size >= 2 }
            compose.onNodeWithText(context.getString(R.string.favorite_collecting)).assertIsDisplayed()
            assertTrue(transfers.isEmpty())
            compose.runOnIdle { page = 1 }
            compose.onNodeWithContentDescription(label).assertDoesNotExist()
            gate.countDown()
            compose.waitUntil(30_000) { songs.all { container.downloads.completed(it.id) != null } }
            compose.runOnIdle { page = 2 }
            compose.onNodeWithContentDescription(label).assertDoesNotExist()
            compose.runOnIdle { page = 0 }
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(context.getString(R.string.favorite_downloaded)).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(listOf(1,2), requests.toList())
            assertEquals(3, transfers.size)
        } finally {
            gate.countDown()
            compose.runOnIdle {
                page = -1
                container.favoriteDownloads.stop()
                container.downloads.remove(songs.map { it.id })
            }
            container.connectionPreferences.setAllowLocalHttp(oldHttp)
            container.settings.value = oldSettings
            runBlocking {
                container.session.logout()
                if (previous != null) container.server.remember(previous.toString())
            }
            web.close()
        }
    }
}
