// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.app.job.JobScheduler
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
import app.caimack.playback.AutoDownloadJob
import app.caimack.playback.Background
import app.caimack.session.SessionState
import app.caimack.storage.sha256
import app.caimack.sync.playCached
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FavoriteBatchUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as CaimackApp).container
    private val downloads get() = container.downloads
    private val operation get() = container.favoriteDownloads
    private val pages = ConcurrentLinkedQueue<Int>()
    private val audio = ConcurrentLinkedQueue<String>()
    private val gate = CountDownLatch(1)
    @Volatile private var unavailable: String? = null
    @Volatile private var repeatPage = false
    @Volatile private var holdPage = false
    private var screen by mutableIntStateOf(0)
    private val original = UserSettings(quality = "Original")
    private val button get() = context.getString(R.string.favorite_download_all)

    private fun library(size: Int, block: (List<Track>) -> Unit) {
        check(context.packageName.endsWith(".uitest"))
        val mp3 = instrumentation.context.assets.open("sync/tone.mp3").use { it.readBytes() }
        val version = sha256(mp3)
        val songs = (1..size).map {
            Track("fav-$size-$it", "Song $it", "artist", "Artist", durationSeconds = 2,
                mediaVersion = version, isFavorite = true)
        }
        val preparingRestart = size == 537 && InstrumentationRegistry.getArguments().getString("offlineFavorites") == "prepare"
        val account = """{"id":"owner-$size","username":"tester"}"""
        val hint = Base64.getUrlEncoder().withoutPadding().encodeToString(account.toByteArray())
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.url
                    val response = MockResponse.Builder()
                    when (url.encodedPath) {
                        "/api/auth/login", "/api/auth/me" -> {
                            if (preparingRestart) response.addHeader("Set-Cookie", "ms_session=$hint; Max-Age=600; Path=/")
                            response.body(account)
                        }
                        "/api/favorites", "/api/history/recent" -> {
                            val page = url.queryParameter("page")?.toInt() ?: 1
                            val limit = url.queryParameter("pageSize")?.toInt() ?: 50
                            if (limit == 200) pages += page
                            if (limit == 200 && page == 2 && holdPage) gate.await(30, TimeUnit.SECONDS)
                            val offset = if (limit == 200 && page == 2 && repeatPage) 0 else (page - 1) * limit
                            val items = songs.drop(offset).take(limit)
                            response.body(container.json.encodeToString(Paged(items, size, page, limit)))
                        }
                        else -> if (url.encodedPath.endsWith("/stream")) {
                            audio += url.pathSegments[2]
                            if (url.pathSegments[2] == unavailable) return response.code(404).build()
                            if (size == 5000 && url.pathSegments[2] != songs.first().id)
                                gate.await(30, TimeUnit.SECONDS)
                            return response.addHeader("Content-Type","audio/mpeg").body(Buffer().write(mp3)).build()
                        } else return response.code(204).build()
                    }
                    return response.addHeader("Content-Type", "application/json").build()
                }
            }
            start()
        }
        val settings = container.settings.value
        val oldHttp = container.connectionPreferences.allowLocalHttp.value
        val previous = container.server.url.value
        val prefs = container.playbackPrefs
        val enabled = prefs.autoDownloads.value
        val limit = prefs.favoritesLimit.value
        var keepForRestart = false
        try {
            // A previous test or installation may already have scheduled an
            // automatic selection. Only measure pages issued by this command.
            prefs.setAutoDownloads(false)
            if (Build.VERSION.SDK_INT >= 37) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
            if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
            container.connectionPreferences.setAllowLocalHttp(true)
            runBlocking { assertNull(container.session.login(server.url("/").toString(), "tester", "pw")) }
            container.settings.value = original
            compose.setContent {
                CaimackTheme(dark = true) {
                    CompositionLocalProvider(LocalContainer provides container, LocalSnackbar provides remember { SnackbarHostState() }) {
                        when (screen) {
                            0 -> FavoritesScreen { _, _ -> fail() }
                            1 -> RecentScreen { _, _ -> fail() }
                            2 -> SettingsScreen(SettingsCategory.Downloads)
                        }
                    }
                }
            }
            compose.waitUntil(20_000) {
                !container.libraryCache.offline.value &&
                    compose.onAllNodesWithContentDescription(button).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("Unexpected bulk pages before a tap: $pages", pages.isEmpty())
            block(songs)
            keepForRestart = preparingRestart
        } finally {
            gate.countDown()
            compose.runOnIdle { screen = -1 }
            operation.cancel()
            runBlocking {
                if (container.syncStore.active) container.setFullSync(context, signedIn(), false)
                downloads.awaitIdle()
            }
            if (!keepForRestart) {
                val ids = songs.map { it.id }
                compose.runOnIdle { downloads.remove(ids) }
                // Service removals finish asynchronously. Give each indexed file
                // time to drain without driving Compose frames during teardown.
                runBlocking {
                    withTimeout(240_000) {
                        while (ids.any { downloads.entry(it) != null }) delay(100)
                    }
                }
                prefs.setFavoritesLimit(limit)
                prefs.setAutoDownloads(enabled)
                container.connectionPreferences.setAllowLocalHttp(oldHttp)
                container.settings.value = settings
                runBlocking {
                    container.session.logout()
                    if (previous != null) container.server.remember(previous.toString())
                }
            }
            server.close()
        }
    }

    @Test fun immediateCancellationDoesNotLeaveTheOperationCollecting() {
        library(201) {
            compose.runOnIdle {
                operation.start()
                operation.cancel()
            }
            compose.waitUntil(5_000) { !operation.state.value.running }
            assertFalse(operation.state.value.collecting)
            assertTrue(audio.isEmpty())
        }
    }

    /** Optional second invocation after stopping the app and enabling airplane mode. */
    @Test fun allPagesAndPlaybackSurviveProcessDeathOffline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("offlineFavorites") == "read")
        check(context.packageName.endsWith(".uitest"))
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        assertNull(connectivity.activeNetwork)
        val ids = (1..537).map { "fav-537-$it" }
        runBlocking {
            withTimeout(20_000) { container.session.state.first { it !is SessionState.Restoring } }
            assertEquals("owner-537", signedIn().id)
            assertEquals(200, container.playbackPrefs.favoritesLimit.value)
            withTimeout(20_000) {
                container.localLibrary.first { it.account == container.accountKey && it.trackIds.containsAll(ids) }
            }
            val owner = checkNotNull(container.syncStore.downloadOwner)
            assertEquals(ids.toSet(), downloads.pinned(owner))
            container.playbackPrefs.setFavoritesLimit(50)
            withContext(Dispatchers.Main) { downloads.pruneAutomatic(ids.take(50).toSet()) { true } }
            downloads.awaitIdle()
            assertTrue(ids.all { downloads.completed(it) != null })
            val stored = (1..3).flatMap { container.api.favorites(it, 200).items }
            assertEquals(ids.toSet(), stored.map { it.id }.toSet())
            for (id in listOf(ids.first(), ids.last())) playCached(context, downloads, id)
        }
        compose.setContent {
            CaimackTheme(dark = true) {
                CompositionLocalProvider(
                    LocalContainer provides container,
                    LocalOfflineLibrary provides true,
                    LocalAvailableTracks provides ids.toSet(),
                    LocalSnackbar provides remember { SnackbarHostState() },
                ) { FavoritesScreen { _, _ -> fail() } }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Song 1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(button).assertIsNotEnabled()
    }

    private fun signedIn() = (container.session.state.value as SessionState.SignedIn).user

    private fun automatic(songs: List<Track>) {
        runBlocking {
            assertEquals(songs.size, downloads.addInBackground(songs, original).size)
            downloads.awaitIdle()
        }
        assertTrue(songs.all { downloads.completed(it.id) != null })
    }

    @Test fun requestsAfterLoginReconcileThePausedQueueWithoutBypassingFullSync() = library(2) { songs ->
        // Recreate the window after login where the previous session left Media3 paused.
        runBlocking { downloads.stopSelective() }
        automatic(songs.take(1))
        val next = songs.takeLast(1)
        runBlocking {
            container.setFullSync(context, signedIn(), true)
            container.sync.pause()
            assertTrue(downloads.addInBackground(next, original).isEmpty())
            downloads.add(next, original, { true })
            assertTrue(downloads.pinned(checkNotNull(container.syncStore.downloadOwner)).isEmpty())
            assertEquals(listOf(songs.first().id), audio.toList())
            container.setFullSync(context, signedIn(), false)
            downloads.stopSelective()
            downloads.add(next, original, { true })
        }
        compose.waitUntil(20_000) { downloads.completed(next.single().id) != null }
        assertEquals(songs.map { it.id }, audio.toList())
    }

    @Test fun duplicatePageDoesNotPinOrQueuePartialResults() = library(201) { songs ->
        automatic(songs.take(1))
        audio.clear()
        // Selective downloads work even without a configured full-sync owner.
        val key = sha256(checkNotNull(container.server.url.value).toString() + "\n" + signedIn().id)
        val before = downloads.pinned(key)
        repeatPage = true
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitUntil(20_000) { operation.state.value.listError }
        compose.onNodeWithText(context.getString(R.string.favorite_retry)).assertIsDisplayed()
        assertEquals(listOf(1, 2, 1, 2), pages.toList())
        assertEquals(before, downloads.pinned(key))
        assertTrue(downloads.preparing.value.isEmpty())
        assertTrue(audio.isEmpty())
        assertNotNull(downloads.completed(songs.first().id))
    }

    @Test fun retryAfterAnUnavailableTrackFetchesOnlyTheMissingOriginal() = library(4) { songs ->
        val id = songs[1].id
        unavailable = id
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitUntil(60_000) { !operation.state.value.running && operation.state.value.errors == 1 }
        assertEquals(3, operation.state.value.completed)
        assertTrue(songs.filter { it.id != id }.all { downloads.completed(it.id) != null })
        unavailable = null
        audio.clear()
        compose.onNodeWithText(context.getString(R.string.favorite_retry)).performClick()
        compose.waitUntil(20_000) { operation.state.value.completed == songs.size && !operation.state.value.running }
        assertEquals(0, operation.state.value.errors)
        assertEquals(listOf(id), audio.toList())
        assertEquals(listOf(1, 1), pages.toList())
    }

    @Test fun enablingFullSyncCancelsAnInFlightSelection() = library(401) {
        holdPage = true
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitUntil(20_000) { pages.size == 2 }
        runBlocking { container.setFullSync(context, signedIn(), true) }
        container.sync.pause()
        gate.countDown()
        compose.waitUntil(10_000) { !operation.state.value.running }
        compose.onNodeWithContentDescription(button).assertDoesNotExist()
        assertEquals(listOf(1, 2), pages.toList())
        assertTrue(audio.isEmpty())
        assertTrue(downloads.preparing.value.isEmpty())
    }

    @Test fun cancelDuringEnqueueingKeepsTheExistingDownloadAndTheScreenResponsive() = library(5000) { songs ->
        automatic(songs.take(1))
        compose.onNodeWithContentDescription(button).performClick()
        operation.start()
        compose.waitUntil(60_000) { operation.state.value.total == songs.size && audio.size > 1 }
        compose.runOnIdle { screen = 1 }
        compose.onNodeWithContentDescription(button).assertDoesNotExist()
        compose.runOnIdle { screen = 0 }
        val cancel = context.getString(R.string.downloads_cancel)
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(cancel).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(cancel).performClick()
        compose.waitUntil(15_000) { !operation.state.value.running && downloads.preparing.value.isEmpty() }
        gate.countDown()
        runBlocking { downloads.awaitIdle() }
        assertEquals((1..25).toList(), pages.toList())
        assertNotNull(downloads.completed(songs.first().id))
        assertTrue(songs.none { downloads.pending(it.id) })
        assertTrue(audio.size < songs.size)
    }

    @Test fun pinsAutomaticCopiesAndRestoresTheLimitOnlyWhenFullSyncIsDisabled() = library(537) { songs ->
        automatic(songs.take(100))
        audio.clear()
        compose.onNodeWithContentDescription(button).performClick()
        compose.waitUntil(180_000) { !operation.state.value.running }
        assertEquals(537, operation.state.value.completed)
        assertEquals(0, operation.state.value.errors)
        assertEquals(listOf(1, 2, 3), pages.toList())
        assertEquals(437, audio.size)
        assertEquals(songs.drop(100).map { it.id }.toSet(), audio.toSet())
        runBlocking { downloads.pruneAutomatic(setOf("another")) { true } }
        assertTrue(songs.all { downloads.completed(it.id) != null })
        val prefs = container.playbackPrefs
        val jobs = context.getSystemService(JobScheduler::class.java)
        fun scheduled() = jobs.allPendingJobs.firstOrNull { it.service.className == AutoDownloadJob::class.java.name }
        prefs.setAutoDownloads(true)
        prefs.setFavoritesLimit(200)
        Background.schedule(context)
        assertNotNull(scheduled())
        runBlocking { container.setFullSync(context, signedIn(), true) }
        container.sync.pause()
        assertTrue(container.syncStore.active)
        assertNull(scheduled())
        assertEquals(537, downloads.pinned(checkNotNull(container.syncStore.downloadOwner)).size)
        compose.onNodeWithContentDescription(context.getString(R.string.favorite_downloaded)).assertDoesNotExist()
        compose.runOnIdle { screen = 2 }
        compose.onNodeWithContentDescription(context.getString(R.string.favorite_limit)).assertIsNotEnabled()
        runBlocking { container.setFullSync(context, signedIn(), false) }
        assertEquals(200, prefs.favoritesLimit.value)
        assertTrue(prefs.autoDownloads.value)
        val restored = checkNotNull(scheduled())
        assertEquals(TimeUnit.HOURS.toMillis(6), restored.intervalMillis)
        assertTrue(restored.isRequireCharging)
        assertTrue(restored.flexMillis < restored.intervalMillis)
        Background.schedule(context)
        assertEquals(restored.flexMillis, scheduled()?.flexMillis)
        assertTrue(songs.all { downloads.completed(it.id) != null })
        assertEquals(437, audio.size)
    }
}
