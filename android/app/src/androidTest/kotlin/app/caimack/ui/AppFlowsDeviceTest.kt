// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.Manifest
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.content.res.Configuration
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.api.SearchTopResult
import app.caimack.api.Paged
import app.caimack.api.Album
import app.caimack.api.AlbumDetail
import app.caimack.api.HomeBlock
import app.caimack.api.HomeFeed
import app.caimack.api.Playlist
import app.caimack.api.PlaylistDetail
import app.caimack.api.SearchResults
import app.caimack.api.Track
import app.caimack.api.Artist
import app.caimack.api.Recap
import app.caimack.api.RecapArtist
import app.caimack.api.RecapTrack
import app.caimack.api.User
import app.caimack.session.SessionState
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import okio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AppFlowsDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as CaimackApp).container
    private val web = MockWebServer()
    private val originalLanguage = container.appearance.language
    private val originalPlayerEffects = container.appearance.playerEffects.value
    private val originalColorway = container.appearance.colorway.value
    private val originalLocalHttp = container.connectionPreferences.allowLocalHttp.value
    private val user = User("app-flows", "Виктор")
    private val original = listOf(
        Track("first", "Ночной город", "artist", "Электрические сны", durationSeconds = 214),
        Track("second", "Тепло твоих рук", "artist", "Электрические сны", durationSeconds = 185),
        Track("third", "На последнем поезде", "artist", "Электрические сны", durationSeconds = 247),
    )
    @Volatile private var tracks = original
    @Volatile private var favoriteSummaryGate: CountDownLatch? = null
    @Volatile private var favoriteSummaryTotal: Int? = null
    private val favoriteSummaryRequests = AtomicInteger()
    private val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
    private val localized = context.createConfigurationContext(configuration)
    private fun label(id: Int) = localized.getString(id)

    @Before
    fun start() = runBlocking {
        check(context.packageName.endsWith(".uitest")) { "App flow tests require the isolated test package" }
        container.connectionPreferences.setAllowLocalHttp(true)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        if (android.os.Build.VERSION.SDK_INT >= 37) InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        Remote.standalone.cache.clear()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                fun json(value: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(value).build()
                return when {
                    path == "/api/auth/login" || path == "/api/auth/me" -> json(Json.encodeToString(user))
                    path == "/api/config" -> json("{\"recommendationsEnabled\":true}")
                    path == "/api/experiments/audiobooks" -> json("{\"enabled\":false}")
                    path == "/api/sync/identity" -> json("{\"serverId\":\"app-fixture\",\"userId\":\"${user.id}\"}")
                    path == "/api/sync/actions" -> {
                        val actions = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("actions").jsonArray
                        val results = actions.map { mapOf("id" to it.jsonObject.getValue("id").jsonPrimitive.content, "status" to "applied") }
                        json(Json.encodeToString(mapOf("results" to results)))
                    }
                    path == "/api/tracks/lookup" -> json(Json.encodeToString(tracks))
                    path == "/api/me/settings" -> json("{\"quality\":\"Original\"}")
                    path == "/api/me/library" -> json("""[{"kind":"album","id":"album-0","title":"Ночной город","subtitle":"Электрические сны","hasImage":false,"savedAt":"2026-11-15T09:00:00Z","trackCount":3,"durationSeconds":646},{"kind":"playlist","id":"review","title":"Вечерний маршрут","subtitle":"Виктор","hasImage":false,"savedAt":"2026-11-15T09:00:00Z","trackCount":3,"durationSeconds":646}]""")
                    path == "/api/me/library/folders" -> json("""[{"id":"review-folder","name":"На вечер","parentId":null,"createdAt":"2026-11-15T09:00:00Z"}]""")
                    path == "/api/me/library/order" -> json("{}")
                    path == "/api/home/feed" -> json("{\"blocks\":[]}")
                    path == "/api/search/popular" -> json(Json.encodeToString(SearchResults()))
                    path == "/api/playlists" || path == "/api/playlists/public" -> json(Json.encodeToString(listOf(Playlist("review", "Вечерний маршрут", ownerId = user.id, ownerName = user.username, trackCount = tracks.size))))
                    path == "/api/playlists/review" -> json(Json.encodeToString(PlaylistDetail("review", "Вечерний маршрут", description = "Музыка, чтобы выдохнуть после длинного дня", ownerId = user.id, ownerName = user.username, tracks = tracks)))
                    path.startsWith("/api/playlists/review/tracks/") && request.method == "DELETE" -> {
                        tracks = tracks.filterNot { it.id == path.substringAfterLast('/') }
                        MockResponse.Builder().code(204).build()
                    }
                    path == "/api/playlists/review/tracks" && request.method == "POST" -> {
                        tracks = tracks + original.filter { candidate -> tracks.none { it.id == candidate.id } }
                        MockResponse.Builder().code(204).build()
                    }
                    path == "/api/playlists/review/tracks/order" -> {
                        tracks = original.filter { candidate -> tracks.any { it.id == candidate.id } }
                        MockResponse.Builder().code(204).build()
                    }
                    path == "/api/favorites" && request.url.queryParameter("pageSize") == "1" -> {
                        favoriteSummaryRequests.incrementAndGet()
                        favoriteSummaryGate?.await(20, TimeUnit.SECONDS)
                        json(Json.encodeToString(Paged(tracks.take(1), favoriteSummaryTotal ?: tracks.size, 1, 1)))
                    }
                    path == "/api/favorites" || path == "/api/history/recent" || path == "/api/tracks" -> json(Json.encodeToString(Paged(tracks, tracks.size, 1, 50)))
                    path == "/api/genres" -> json("[]")
                    path == "/api/artists" || path == "/api/albums" -> json("""{"items":[],"total":0,"page":1,"pageSize":60,"totalPages":0}""")
                    else -> MockResponse.Builder().code(204).build()
                }
            }
        }
        web.start()
        check(container.session.login(web.url("/").toString(), user.username, "app-fixture") == null)
    }

    @After
    fun stop() {
        container.player.stop()
        container.appearance.setPlayerEffects(originalPlayerEffects)
        container.appearance.setLanguage(originalLanguage)
        container.appearance.setColorway(originalColorway)
        container.session.expire()
        container.connectionPreferences.setAllowLocalHttp(originalLocalHttp)
        Remote.standalone.cache.clear()
        web.close()
    }

    @Test fun miniPlayerSavesThePlayingTrack() {
        serveSilentTracks()
        val track = original.first().copy(id = "save-track")
        compose.runOnIdle { container.player.play(listOf(track), 0) }
        compose.waitUntil(10_000) { container.player.state.value.playing }
        val save = compose.onNode(hasTestTag("mini-player-save"))
        save.performClick()
        compose.waitUntil(5_000) { container.favorites.isFavorite(track) }
        save.assertIsSelected()
    }

    @Test fun changingLibraryDensityPersistsTheChoice() {
        val previous = container.appearance.libraryDensity.value
        try {
            container.appearance.setLanguage("ru")
            container.appearance.setLibraryDensity(LibraryDensity.Comfortable)
            compose.activityRule.scenario.recreate()
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("плотность")
            compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
            compose.onNodeWithText(label(R.string.settings_density_comfortable)).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.settings_density_spacious)).performClick()
            assertEquals(LibraryDensity.Spacious, Appearance(context).libraryDensity.value)
        } finally {
            container.appearance.setLibraryDensity(previous)
        }
    }

    @Test fun undoRestoresRemovedPlaylistTrack() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Вечерний маршрут").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Вечерний маршрут").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original.first().title).fetchSemanticsNodes().isNotEmpty() }
        check((container.session.state.value as? SessionState.SignedIn)?.user?.id == user.id)
        compose.onAllNodesWithContentDescription(label(R.string.menu_more))[0].performClick()
        compose.onNodeWithText(label(R.string.playlist_remove_track)).performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.action_undo)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.action_undo)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original.first().title).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun trackInformationIncludesAudioMetadata() {
        tracks = original.map { it.copy(codec = "flac", bitrateKbps = 950, sampleRateHz = 44100,
            bitsPerSample = 24, albumTitle = "Test album", genreName = "Electronic",
            originalFileName = "02 - Test track.flac", createdAt = "2026-11-06T10:00:00Z", hasLyrics = true) }
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Вечерний маршрут").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Вечерний маршрут").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(label(R.string.menu_more)).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription(label(R.string.menu_more))[0].performClick()
        compose.onNodeWithText(label(R.string.track_info_title)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.track_info_audio)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("44100 Hz").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("24 bit").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("02 - Test track.flac").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun playerEffectsCanBeDisabledInSettingsAndPersist() {
        container.appearance.setLanguage("ru")
        container.appearance.setPlayerEffects(true)
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("эффекты")
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performImeAction()
        compose.onNodeWithText(label(R.string.settings_player_effects)).performClick()
        compose.runOnIdle {
            assertTrue(!container.appearance.playerEffects.value)
            assertTrue(!Appearance(context).playerEffects.value)
        }
        compose.onNodeWithText(label(R.string.settings_player_effects)).performClick()
        compose.runOnIdle { assertTrue(container.appearance.playerEffects.value) }
    }

    private fun tab(id: Int) = compose.onNode(hasText(label(id)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab))

    private fun selectDownloadedFilter() {
        val filters = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val downloaded = label(R.string.collection_downloaded)
        compose.onNode(filters).performScrollToNode(hasText(downloaded))
        compose.onNodeWithText(downloaded).assertIsDisplayed().performClick().assertIsSelected()
    }

    private fun awaitLabel(value: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun headersStayAlignedAndLibraryFoldersSlideInBothDirections() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val avatar = compose.onNode(hasText("В") and hasClickAction())
        val homeBounds = avatar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        tab(R.string.nav_search).performClick()
        assertEquals(homeBounds, avatar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        tab(R.string.nav_library).performClick()
        awaitLabel("На вечер")
        assertEquals(homeBounds, avatar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        val downloads = compose.onNodeWithContentDescription(label(R.string.downloads_title))
        val search = compose.onNodeWithContentDescription(label(R.string.collection_search))
        assertTrue(downloads.fetchSemanticsNode().boundsInRoot.right <= search.fetchSemanticsNode().boundsInRoot.left)
        compose.onNode(hasTestTag("library-entry:downloads")).assertDoesNotExist()

        val folder = compose.onNode(hasText("На вечер") and hasClickAction())
        val up = compose.onNodeWithContentDescription(label(R.string.folders_up))
        val start = folder.fetchSemanticsNode().positionInRoot.x
        compose.mainClock.autoAdvance = false
        try {
            folder.performClick()
            compose.mainClock.advanceTimeBy(SCREEN_TRANSITION_MS / 2L)
            assertTrue(folder.fetchSemanticsNode().positionInRoot.x < start)
            val entering = up.fetchSemanticsNode().positionInRoot.x
            compose.mainClock.advanceTimeBy(SCREEN_TRANSITION_MS.toLong())
            val settled = up.assertIsDisplayed().fetchSemanticsNode().positionInRoot.x
            assertTrue(entering > settled)
            up.performClick()
            compose.mainClock.advanceTimeBy(SCREEN_TRANSITION_MS / 2L)
            assertTrue(up.fetchSemanticsNode().positionInRoot.x > settled)
            assertTrue(folder.fetchSemanticsNode().positionInRoot.x < start)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        folder.assertIsDisplayed()
        downloads.performClick()
        compose.onNodeWithText(label(R.string.downloads_title)).assertIsDisplayed()
    }

    @Test fun libraryRestoresFolderFilterAndScrollAfterVisitingSearch() {
        val oldGrid = container.appearance.libraryGrid.value
        val previous = web.dispatcher
        val songs = List(45) { original.first().copy(id = "s$it", title = "Song $it") }
        val record = AlbumDetail("test-album", "Nested album", "artist", "Artist", tracks = songs)
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.encodedPath) {
                    "/api/me/library" -> """[{"kind":"album","id":"test-album","title":"Nested album","folderId":"review-folder","subtitle":"Artist","hasImage":false,"savedAt":"2026-11-15T09:00:00Z","trackCount":45}]"""
                    "/api/albums/test-album" -> Json.encodeToString(record)
                    else -> return previous.dispatch(request)
                }
                return MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        try {
            container.appearance.setLanguage("ru")
            container.appearance.setLibraryGrid(false)
            compose.activityRule.scenario.recreate()
            tab(R.string.nav_library).performClick()
            awaitLabel("На вечер")
            compose.onNodeWithContentDescription(label(R.string.collection_grid)).performClick()
            assertTrue(Appearance(context).libraryGrid.value)
            compose.onNodeWithText("На вечер").performClick()
            compose.onNodeWithText(label(R.string.nav_albums)).performClick()
            compose.onNodeWithText("Nested album").performClick()
            awaitLabel("Song 0")
            val list = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
            compose.onNode(list).performScrollToIndex(22)
            val row = compose.onNodeWithText("Song 21").assertIsDisplayed()
            tab(R.string.nav_search).performClick().assertIsSelected()
            tab(R.string.nav_library).performClick().assertIsSelected()
            row.assertIsDisplayed()
            compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
            compose.onNodeWithText("Nested album").assertIsDisplayed()
            compose.onNodeWithText(label(R.string.nav_albums)).assertIsSelected()
            compose.onNodeWithContentDescription(label(R.string.collection_list)).assertIsDisplayed()
            tab(R.string.nav_library).performClick()
            compose.onNodeWithText("Nested album").assertDoesNotExist()
            compose.onNodeWithText(label(R.string.nav_albums)).assertIsNotSelected()
        } finally {
            container.appearance.setLibraryGrid(oldGrid)
        }
    }

    @Test fun pagedSearchRestoresScrollAndReselectionReturnsToTop() {
        val previous = web.dispatcher
        val songs = List(120) { original.first().copy(id = "s$it", title = "Song $it") }
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath != "/api/tracks") return previous.dispatch(request)
                val page = request.url.queryParameter("page")!!.toInt()
                val tracks = songs.drop((page - 1) * TRACK_PAGE_SIZE).take(TRACK_PAGE_SIZE)
                val body = Json.encodeToString(Paged(tracks, songs.size, page, TRACK_PAGE_SIZE))
                return MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        tab(R.string.nav_search).performClick()
        compose.onNodeWithText(label(R.string.nav_tracks)).performClick()
        awaitLabel("Song 0")
        val list = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onNode(list).performScrollToIndex(50)
        awaitLabel("Song 50")
        compose.onNode(list).performScrollToIndex(79)
        compose.onNodeWithText("Song 76").assertIsDisplayed()
        tab(R.string.nav_library).performClick()
        tab(R.string.nav_search).performClick()
        awaitLabel("Song 76")
        compose.onNodeWithText("Song 76").assertIsDisplayed()
        tab(R.string.nav_search).performClick()
        awaitLabel("Song 0")
    }

    @Test fun typingKeepsThePublicPlaylistFilter() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        tab(R.string.nav_search).performClick()
        val filters = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        compose.onNode(filters).performScrollToNode(hasText(label(R.string.nav_playlists)))
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        val public = compose.onNodeWithText(label(R.string.playlists_public))
        public.performClick().assertIsSelected()
        val input = compose.onNodeWithContentDescription(label(R.string.search_placeholder))
        input.performTextInput("В")
        awaitLabel(label(R.string.search_one_more))
        input.performTextInput("е")
        awaitLabel("Вечерний маршрут")
        public.assertIsSelected()
    }

    @Test fun shortSearchShowsPlaylistsAlbumsAndOnlyOneCopyOfTopTrack() {
        val first = original[0].copy(title = "Nocturne", albumTitle = "First edition")
        val second = original[1].copy(title = "Nocturne", albumTitle = "Live edition")
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath != "/api/search") return previous.dispatch(request)
                val response = if (request.url.queryParameter("q") == "No") {
                    SearchResults(tracks = listOf(first, second), top = SearchTopResult("Track", track = first),
                        playlists = listOf(Playlist("review", "Northern lights", trackCount = 3)))
                } else SearchResults(playlists = emptyList())
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body(Json.encodeToString(response)).build()
            }
        }
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        tab(R.string.nav_search).performClick()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).performTextInput("No")
        awaitLabel("Nocturne")
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).performImeAction()
        compose.onAllNodesWithText("Nocturne").assertCountEquals(2)
        compose.onNodeWithText("First edition", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Live edition").assertIsDisplayed()
        compose.onNodeWithText("Northern lights").performScrollTo().performClick()
        awaitLabel("Вечерний маршрут")
        tab(R.string.nav_search).performClick()
        compose.onNodeWithText("Northern lights").assertIsDisplayed()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun downloadedAlbumQueuesOnlyLocalTracksAndCancellingKeepsExistingCopies() {
        serveSilentTracks()
        val previous = web.dispatcher
        val release = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val songs = original.map { it.copy(id = "download-${it.id}", albumId = "album-0", albumTitle = "Ночной город") }
        val saved = listOf(songs[0], songs[2])
        val record = AlbumDetail("album-0", "Ночной город", "artist", "Artist", tracks = songs)
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/api/albums/album-0") return MockResponse.Builder()
                    .addHeader("Content-Type", "application/json").body(Json.encodeToString(record)).build()
                if (request.url.encodedPath == "/api/tracks/${songs[1].id}/stream") {
                    blocked.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
                return previous.dispatch(request)
            }
        }
        try {
            container.appearance.setLanguage("ru")
            compose.activityRule.scenario.recreate()
            runBlocking { container.downloads.add(saved, app.caimack.api.UserSettings("Original"), active = { true }) }
            compose.waitUntil(15_000) { saved.all { it.id in container.localLibrary.value.trackIds } }
            tab(R.string.nav_library).performClick()
            awaitLabel("Ночной город")
            selectDownloadedFilter()
            compose.onNodeWithText("Скачано 2 из 3").assertIsDisplayed()
            compose.onNodeWithText("Ночной город").performClick()
            awaitLabel(songs[2].title)
            compose.onNodeWithText(songs[1].title).assertDoesNotExist()
            compose.onNodeWithText(songs[2].title).performClick()
            compose.waitUntil(10_000) { container.player.state.value.current?.id == songs[2].id }
            assertEquals(saved.map { it.id }, container.player.state.value.queue.map { it.id })
            assertTrue(container.radio.state.value.downloadedOnly)
            compose.runOnIdle { container.player.pause() }
            tab(R.string.nav_home).performClick()
            compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
            compose.onNodeWithText(localized.getString(R.string.player_from_album, record.title)).performClick()
            compose.onNodeWithText("Скачано 2 из 3", substring = true).assertIsDisplayed()
            compose.onNodeWithText(songs[1].title).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.downloads_add)).performClick()
            assertTrue(blocked.await(10, TimeUnit.SECONDS))
            compose.onNodeWithContentDescription(label(R.string.downloads_cancel)).performClick()
            release.countDown()
            compose.waitUntil(10_000) { songs[1].id !in container.downloads.state.value }
            assertTrue(saved.all { container.downloads.completed(it.id) != null })
        } finally {
            release.countDown()
            compose.runOnIdle { container.player.stop(); container.downloads.remove(songs.map { it.id }) }
            compose.waitUntil(10_000) { songs.none { it.id in container.downloads.state.value } }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun playlistPreparationCanBeCancelledAfterChangingTabs() {
        serveSilentTracks()
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val playlist = PlaylistDetail("review", "Вечерний маршрут", tracks = original)
        container.downloadedCatalog.remember(playlist)
        val saved = original.last()
        val release = CompletableDeferred<Unit>()
        val downloads = container.downloads
        val ids = original.map { it.id }
        try {
            runBlocking { downloads.add(listOf(saved), app.caimack.api.UserSettings("Original"), active = { true }) }
            compose.waitUntil(15_000) { container.localLibrary.value.collections["playlist" to playlist.id] == 1 }
            tab(R.string.nav_library).performClick()
            awaitLabel(playlist.name)
            selectDownloadedFilter()
            compose.onNodeWithText(playlist.name).performClick()
            awaitLabel(saved.title)
            compose.onNodeWithText(original[1].title).assertDoesNotExist()
            compose.onNodeWithText(saved.title).performClick()
            compose.waitUntil(10_000) { container.player.state.value.current?.id == saved.id }
            compose.runOnIdle { container.player.pause() }
            assertEquals(listOf(saved.id), container.player.state.value.queue.map { it.id })
            val adding = container.scope.launch {
                downloads.add(original, app.caimack.api.UserSettings("Original"), active = { true }) { release.await() }
            }
            compose.waitUntil(10_000) { downloads.preparing.value.contains(original.first().id) }
            tab(R.string.nav_search).performClick()
            tab(R.string.nav_library).performClick()
            compose.onNodeWithContentDescription(label(R.string.downloads_cancel)).performClick()
            release.complete(Unit)
            runBlocking { adding.join() }
            assertTrue(downloads.preparing.value.none { it in ids })
            assertEquals(listOf(saved.id), ids.filter { it in downloads.state.value })
            compose.onNodeWithContentDescription(label(R.string.downloads_add)).performClick()
            compose.waitUntil(15_000) { ids.all { downloads.completed(it) != null } }
            compose.onNodeWithContentDescription(label(R.string.downloads_remove)).performClick()
            compose.onNodeWithText(label(R.string.downloads_confirm_remove)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.action_cancel)).performClick()
            assertTrue(ids.all { downloads.completed(it) != null })
        } finally {
            release.complete(Unit)
            compose.runOnIdle {
                container.player.stop()
                downloads.cancelPending(ids)
                downloads.remove(ids)
            }
            compose.waitUntil(10_000) { ids.none { it in downloads.state.value } }
        }
    }

    @Test
    fun monthlyRecapNavigatesFromHomeAndSavesPoster() {
        val songs = original.mapIndexed { index, track -> track.copy(hasCover = false, isFavorite = index == 0) }
        val featured = Artist("artist", "Электрические сны", hasImage = false)
        val recap = Recap(
            year = 2026, month = 11, listenedSeconds = 102840, plays = 482, distinctTracks = 203, distinctArtists = 74,
            previousListenedSeconds = 91000, topTracks = songs.mapIndexed { index, track -> RecapTrack(track, 32 - index * 4) },
            topArtists = listOf(RecapArtist(featured, 62, 9000)), topGenre = "Электроника",
            daySeconds = List(30) { if (it == 18) 8100L else 220L * it }, hourSeconds = List(24) { if (it > 16) 4200L else 500L },
            soundOfMonth = songs.last(), newArtists = 18, newArtistPicks = listOf(featured),
        )
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("sync/tone.mp3").use { it.readBytes() }
        val previous = web.dispatcher
        val saved = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        var export: android.net.Uri? = null
        try {
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    if (path.endsWith("/stream")) {
                        return MockResponse.Builder().code(200).addHeader("Content-Type", "audio/mpeg").body(Buffer().write(audio)).build()
                    }
                    val body = when (path) {
                        "/api/recap" -> Json.encodeToString(recap)
                        "/api/home/feed" -> Json.encodeToString(HomeFeed(listOf(HomeBlock("daily", "dailyMix", "Hero", "Lead", tracks = songs))))
                        else -> return previous.dispatch(request)
                    }
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
                }
            }
            Remote.standalone.cache.clear()
            container.appearance.setLanguage("ru")
            compose.activityRule.scenario.recreate()
            if (compose.onAllNodesWithText("Ваш ноябрь в музыке").fetchSemanticsNodes().isEmpty()) {
                compose.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(2)
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Ваш ноябрь в музыке").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            compose.onNodeWithText("Ваш ноябрь в музыке").performClick()
            compose.mainClock.advanceTimeBy(320)
            compose.onAllNodesWithContentDescription(label(R.string.recap_pause)).fetchSemanticsNodes().firstOrNull()?.let {
                compose.onNodeWithContentDescription(label(R.string.recap_pause)).performClick()
            }
            compose.mainClock.advanceTimeBy(80)
            compose.mainClock.autoAdvance = true
            compose.onNodeWithText("Ноябрь").assertIsDisplayed()

            compose.onNode(isDialog()).performTouchInput {
                swipe(Offset(width * 0.8f, height * 0.55f), Offset(width * 0.23f, height * 0.55f))
            }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText(label(R.string.recap_time_eyebrow)).assertIsDisplayed()
            repeat(3) { compose.onNodeWithContentDescription(label(R.string.recap_next)).performClick() }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText(label(R.string.recap_repeat_label)).assertIsDisplayed()
            compose.onNodeWithContentDescription("${label(R.string.action_play)} ${songs[1].title}").assertIsDisplayed()
            compose.onNodeWithText(label(R.string.recap_add_favorite)).performClick()
            compose.onNodeWithText(label(R.string.recap_favorited)).assertIsDisplayed()

            repeat(5) { compose.onNodeWithContentDescription(label(R.string.recap_next)).performClick() }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText("Ноябрь в цифрах").assertIsDisplayed()
            compose.onNodeWithText(label(R.string.recap_save_png)).performClick()
            compose.waitUntil(10_000) {
                context.contentResolver.query(
                    saved, arrayOf(MediaStore.Images.Media._ID),
                    "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.IS_PENDING} = 0",
                    arrayOf("caimack-2026-11.png"), "${MediaStore.Images.Media._ID} DESC",
                )?.use { cursor -> if (cursor.moveToFirst()) export = ContentUris.withAppendedId(saved, cursor.getLong(0)) }
                export != null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(checkNotNull(export)).use { BitmapFactory.decodeStream(it, null, bounds) }
            assertTrue(bounds.outWidth > 0 && bounds.outHeight > 0)
            compose.onNodeWithText(label(R.string.recap_play_top)).performClick()
            compose.waitUntil(10_000) { container.player.state.value.queue.take(songs.size).map { it.id } == songs.map { it.id } }
            compose.onNodeWithContentDescription(label(R.string.recap_again)).performClick()
            compose.onNodeWithText("Ноябрь").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            export?.let { context.contentResolver.delete(it, null, null) }
            web.dispatcher = previous
        }
    }

    @Test
    fun newYearDecorationsAndPaletteAreIndependent() {
        val savedMode = container.appearance.newYearMode.value
        val previous = web.dispatcher
        try {
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when (request.url.encodedPath) {
                        "/api/config" -> """{"recommendationsEnabled":true,"version":"${app.caimack.BuildConfig.VERSION_NAME}"}"""
                        "/api/home/feed" -> Json.encodeToString(HomeFeed(listOf(
                            HomeBlock("daily", "dailyMix", "Hero", "Lead", tracks = original),
                        )))
                        else -> return previous.dispatch(request)
                    }
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
                }
            }
            Remote.standalone.cache.clear()
            container.appearance.setLanguage("ru")
            container.appearance.setColorway(Colorway.Graphite)
            container.appearance.setNewYearMode(NewYearMode.Off)
            compose.activityRule.scenario.recreate()

            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_experimental)).performScrollTo().performClick()
            compose.onNodeWithContentDescription(label(R.string.settings_new_year)).performClick()
            compose.onNodeWithText(label(R.string.settings_new_year_on)).performClick()
            assertEquals(NewYearMode.On, Appearance(context).newYearMode.value)
            assertEquals(Colorway.Graphite, Appearance(context).colorway.value)

            compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.radio_mine)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
            compose.onNode(hasText(label(R.string.settings_colorway_new_year)) and hasClickAction())
                .performScrollTo().performClick().assertIsSelected()
            compose.runOnIdle { assertEquals(Colorway.NewYear, Appearance(context).colorway.value) }
            compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_experimental)).performScrollTo().performClick()
            compose.onNodeWithContentDescription(label(R.string.settings_new_year)).performClick()
            compose.onNodeWithText(label(R.string.settings_new_year_off)).performClick()
            assertEquals(Colorway.NewYear, Appearance(context).colorway.value)
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
            compose.onNodeWithText(label(R.string.settings_colorway_new_year)).assertDoesNotExist()
        } finally {
            container.appearance.setNewYearMode(savedMode)
            web.dispatcher = previous
        }
    }

    @Test fun catalogCategoriesOpenFromSearchWithNoQuery() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("На вечер").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText("На вечер") and hasClickAction()).performClick()
        compose.onNodeWithContentDescription(label(R.string.folders_up)).assertIsDisplayed()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        val artists = hasText(label(R.string.nav_artists)) and hasClickAction()
        compose.onNode(artists).performClick().assertIsSelected()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.artists_empty)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.artists_empty)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.collection_clear_filter)).performClick()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).assertIsDisplayed()
    }

    @Test fun favoriteCountKeepsLastValueUntilRefreshCompletes() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val folderTag = "library-entry:folder:review-folder"
        val libraryTab = hasText(label(R.string.nav_library)) and hasClickAction()
        fun countLabel(count: Int) = localized.resources.getQuantityString(R.plurals.count_tracks, count, count)
        fun waitForCount(count: Int) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(countLabel(count)).fetchSemanticsNodes().isNotEmpty()
        }

        val initial = CountDownLatch(1)
        val refresh = CountDownLatch(1)
        try {
            favoriteSummaryTotal = 7
            favoriteSummaryGate = initial
            compose.onNode(libraryTab).performClick()
            compose.waitUntil(10_000) { favoriteSummaryRequests.get() > 0 }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(folderTag)).fetchSemanticsNodes().isNotEmpty() }
            initial.countDown()
            waitForCount(7)

            compose.onNode(hasText(label(R.string.nav_home)) and hasClickAction()).performClick()
            val priorRequests = favoriteSummaryRequests.get()
            favoriteSummaryTotal = 8
            favoriteSummaryGate = refresh
            compose.onNode(libraryTab).performClick()
            compose.waitUntil(10_000) { favoriteSummaryRequests.get() > priorRequests }
            compose.onNodeWithText(countLabel(7)).assertIsDisplayed()
            refresh.countDown()
            waitForCount(8)
        } finally {
            initial.countDown()
            refresh.countDown()
        }
    }

    @Test fun searchCanBeClearedAfterSubmittingWithTheKeyboard() {
        val album = Album("search-album", "Каталожный альбом", "artist", "Электрические сны")
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.encodedPath) {
                    "/api/albums" -> Json.encodeToString(Paged(listOf(album), 1, 1, 60))
                    "/api/genres" -> """[{"id":"electronic","name":"Electronic","trackCount":16,"coverAlbumIds":[]},{"id":"indie","name":"Indie","trackCount":12,"coverAlbumIds":[]},{"id":"rock","name":"Rock","trackCount":10,"coverAlbumIds":[]},{"id":"jazz","name":"Jazz","trackCount":8,"coverAlbumIds":[]},{"id":"pop","name":"Pop","trackCount":8,"coverAlbumIds":[]},{"id":"folk","name":"Folk","trackCount":6,"coverAlbumIds":[]}]"""
                    "/api/search" -> """{"tracks":${Json.encodeToString(original)},"albums":[],"artists":[],"genres":[]}"""
                    else -> return previous.dispatch(request)
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.genre_electronic)).fetchSemanticsNodes().isNotEmpty() }

        fun checkCategory(category: Int, result: String, count: String? = null) {
            val title = label(category)
            val filters = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
            compose.onNode(filters).performScrollToNode(hasText(title))
            compose.onNode(hasText(title) and hasClickAction()).performClick().assertIsSelected()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(result).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(result).assertIsDisplayed()
            compose.onAllNodesWithText(title).assertCountEquals(1)
            count?.let { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onNodeWithContentDescription(label(R.string.collection_clear_filter)).performClick()
        }

        checkCategory(R.string.nav_albums, album.title, localized.resources.getQuantityString(R.plurals.count_albums, 1, 1))
        checkCategory(R.string.nav_artists, label(R.string.artists_empty))
        checkCategory(R.string.nav_tracks, original.first().title)
        checkCategory(R.string.nav_playlists, "Вечерний маршрут")
        checkCategory(R.string.nav_genres, label(R.string.genre_electronic))

        val searchInput = compose.onNodeWithContentDescription(label(R.string.search_placeholder))
        searchInput.performTouchInput { click() }
        searchInput.performTextInput("ночной")
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original.first().title).fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) {
            var keyboardVisible = false
            compose.activityRule.scenario.onActivity { activity ->
                keyboardVisible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            keyboardVisible
        }
        compose.onNode(hasText(label(R.string.nav_tracks)) and !hasClickAction()).assertIsDisplayed()
        compose.onNode(hasText(label(R.string.nav_search)) and !hasClickAction()).assertDoesNotExist()
        searchInput.performImeAction()
        compose.onNode(hasText(label(R.string.nav_search)) and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.search_clear)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.genre_electronic)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun playlistAndAlbumOpenTheirTracks() {
        val artist = "Полуночный сигнал"
        val albumTitle = "Электрические сны"
        val playlistTitle = "Вечерний маршрут"
        val songs = listOf(
            "Ночной город", "Последний трамвай", "Окна напротив", "Радиоволны", "Полоса света", "До рассвета",
            "Линии на карте", "Тихий район", "Пустой проспект", "Вниз по течению", "Точка на горизонте", "Утро",
        ).mapIndexed { index, title ->
            Track("review-$index", title, "artist", artist, albumId = "album-0", albumTitle = albumTitle,
                durationSeconds = 185 + index * 7, hasCover = false)
        }
        val album = Album("album-0", albumTitle, "artist", artist, year = 2025, trackCount = songs.size, hasCover = false)
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = when (path) {
                    "/api/playlists/review" -> Json.encodeToString(PlaylistDetail("review", playlistTitle,
                        description = "Музыка, чтобы выдохнуть после длинного дня", ownerId = user.id,
                        ownerName = "Редакция Caimack", hasCover = false, tracks = songs))
                    "/api/albums" -> Json.encodeToString(Paged(listOf(album), 1, 1, 60))
                    "/api/albums/album-0" -> Json.encodeToString(AlbumDetail(album.id, album.title, album.artistId,
                        album.artistName, album.year, hasCover = false, tracks = songs))
                    else -> return previous.dispatch(request)
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(playlistTitle).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(playlistTitle).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(songs.first().title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(songs.first().title).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.action_play)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        compose.onNode(hasText(label(R.string.nav_albums)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(albumTitle).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(albumTitle).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(songs.first().title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(songs.first().title).assertIsDisplayed()
    }

    @Test
    fun libraryAndTrackSearchDoNotFetchTheMap() {
        container.appearance.setLanguage("ru")
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/api/library/map") requests.incrementAndGet()
                return previous.dispatch(request)
            }
        }
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        awaitLabel(label(R.string.nav_favorites))
        compose.onNodeWithContentDescription(label(R.string.downloads_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.downloads_title)).assertDoesNotExist()
        tab(R.string.nav_search).performClick()
        compose.onNodeWithText(label(R.string.nav_tracks)).performClick()
        awaitLabel(original.first().title)
        assertEquals(0, requests.get())
    }

    @Test
    fun allPrimaryTabPairsOpenOnlineAndAfterLosingTheServer() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val search = R.string.nav_search
        val library = R.string.nav_library
        val home = R.string.nav_home
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab)
        for (offline in listOf(false, true)) {
            if (offline) {
                web.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(503).build()
                }
                runBlocking { container.api.homeFeed() }
            }
            compose.waitUntil(5_000) { container.libraryCache.offline.value == offline }
            for (page in listOf(search, library, home, library, search, home)) {
                val button = compose.onNode(tab and hasText(label(page)))
                button.performClick().assertIsSelected()
                val expected = when (page) {
                    search -> label(R.string.search_browse_empty)
                    library -> label(R.string.nav_favorites)
                    else -> label(if (offline) R.string.home_empty_downloads else R.string.home_empty_title)
                }
                compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
            }
        }
    }

    private fun serveSilentTracks() {
        val previous = web.dispatcher
        val samples = 8000 * 30
        val audio = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
            repeat(samples) { putShort(0) }
        }.array()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path.endsWith("/stream")) return MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "audio/wav").body(Buffer().write(audio)).build()
                return previous.dispatch(request)
            }
        }
    }
}
