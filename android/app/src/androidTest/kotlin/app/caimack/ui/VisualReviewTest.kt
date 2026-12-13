// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.content.ContentValues
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasAnyDescendant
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
import androidx.compose.ui.test.onNodeWithTag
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
import app.caimack.api.RadioBatch
import app.caimack.api.RecommendedTrack
import app.caimack.api.Artist
import app.caimack.api.Recap
import app.caimack.api.RecapArtist
import app.caimack.api.RecapTrack
import app.caimack.api.User
import app.caimack.playback.PlayerState
import app.caimack.playback.toMediaItem
import app.caimack.widget.NowPlayingWidget
import app.caimack.session.SessionState
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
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
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.graphics.toArgb
import okio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VisualReviewTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as CaimackApp).container
    private val web = MockWebServer()
    private val originalTheme = container.appearance.theme.value
    private val originalLanguage = container.appearance.language
    private val originalFontScale = context.resources.configuration.fontScale
    private val originalDensity = container.appearance.libraryDensity.value
    private val originalPlayerEffects = container.appearance.playerEffects.value
    private val originalColorway = container.appearance.colorway.value
    private val originalLocalHttp = container.connectionPreferences.allowLocalHttp.value
    private val originalMapLayers = context.getSharedPreferences("map_layers", 0).getStringSet("hidden", emptySet())?.toSet()
    private val user = User("visual-review", "Визуальная проверка")
    private val original = listOf(
        Track("first", "Ночной город", "artist", "Электрические сны", durationSeconds = 214),
        Track("second", "Тепло твоих рук", "artist", "Электрические сны", durationSeconds = 185),
        Track("third", "На последнем поезде", "artist", "Электрические сны", durationSeconds = 247),
    )
    @Volatile private var tracks = original
    @Volatile private var favoriteSummaryGate: CountDownLatch? = null
    @Volatile private var favoriteSummaryTotal: Int? = null
    private val favoriteSummaryRequests = AtomicInteger()
    private var screenshotTracks = original
    private val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
    private val localized = context.createConfigurationContext(configuration)
    private fun label(id: Int) = localized.getString(id)

    @Before
    fun start() = runBlocking {
        check(context.packageName.endsWith(".uitest")) { "Visual fixtures require the isolated test package" }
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
                    path == "/api/sync/identity" -> json("{\"serverId\":\"visual-fixture\",\"userId\":\"${user.id}\"}")
                    path == "/api/sync/actions" -> {
                        val actions = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("actions").jsonArray
                        val results = actions.map { mapOf("id" to it.jsonObject.getValue("id").jsonPrimitive.content, "status" to "applied") }
                        json(Json.encodeToString(mapOf("results" to results)))
                    }
                    path == "/api/tracks/lookup" -> json(Json.encodeToString(tracks))
                    path == "/api/me/settings" -> json("{\"quality\":\"Original\"}")
                    path == "/api/me/library" -> json("""[{"kind":"album","id":"album-0","title":"Ночной город","subtitle":"Электрические сны","hasImage":false,"savedAt":"2026-11-15T09:00:00Z","trackCount":3,"durationSeconds":646},{"kind":"playlist","id":"review","title":"Вечерний маршрут","subtitle":"Визуальная проверка","hasImage":false,"savedAt":"2026-11-15T09:00:00Z","trackCount":3,"durationSeconds":646}]""")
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
        check(container.session.login(web.url("/").toString(), user.username, "visual-fixture") == null)
    }

    @After
    fun stop() {
        container.player.stop()
        container.appearance.setPlayerEffects(originalPlayerEffects)
        container.appearance.setTheme(originalTheme)
        container.appearance.setLanguage(originalLanguage)
        container.appearance.setLibraryDensity(originalDensity)
        container.appearance.setColorway(originalColorway)
        context.getSharedPreferences("map_layers", 0).edit().putStringSet("hidden", originalMapLayers).apply()
        shell("settings put system font_scale $originalFontScale")
        container.session.expire()
        container.connectionPreferences.setAllowLocalHttp(originalLocalHttp)
        Remote.standalone.cache.clear()
        web.close()
    }

    private fun shell(command: String) {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private fun capture(name: String, settle: Boolean = true, seedPlayback: Boolean = true, componentTag: String? = null) {
        if (seedPlayback) compose.runOnIdle {
            (container.player.state as MutableStateFlow<PlayerState>).value = PlayerState(queue = screenshotTracks, index = 1)
        }
        compose.waitForIdle()
        if (settle) compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(80) // Let the emulator compositor present the frame before the system screenshot.
        val bitmap = componentTag?.let { compose.onNodeWithTag(it).captureToImage().asAndroidBitmap() }
            ?: checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        saveCapture(name, bitmap)
    }

    private fun saveCapture(name: String, bitmap: Bitmap) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "${InstrumentationRegistry.getArguments().getString("visualPrefix").orEmpty()}$name.png")
            put(MediaStore.Downloads.MIME_TYPE, "image/png")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CaimackReview/checked")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        context.contentResolver.openOutputStream(uri).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, checkNotNull(it)) }
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        bitmap.recycle()
    }

    private fun reviewCover(colour: Int, index: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val canvas = Canvas(bitmap)
        canvas.drawColor(colour)
        paint.color = 0xFFE2CB9E.toInt()
        canvas.drawCircle(230f - index * 42f, 125f + index * 30f, 104f, paint)
        paint.color = 0xFF202B32.toInt()
        paint.strokeWidth = 12f
        repeat(8) { line -> canvas.drawLine(-20f, 210f + line * 18, 340f, 80f + line * 18, paint) }
        paint.color = 0xFFF6EBDD.toInt()
        paint.textSize = 22f
        canvas.drawText("CAIMACK / 0${index + 1}", 20f, 294f, paint)
        return java.io.ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }

    private fun review(dark: Boolean, fontScale: Float, prefix: String) {
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(if (dark) Appearance.DARK else Appearance.LIGHT)
        shell("settings put system font_scale $fontScale")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Вечерний маршрут").fetchSemanticsNodes().isNotEmpty() }
        capture("$prefix-library")
        compose.onNodeWithText("Вечерний маршрут").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original.first().title).fetchSemanticsNodes().isNotEmpty() }
        check((container.session.state.value as? SessionState.SignedIn)?.user?.id == user.id)
        compose.onAllNodesWithContentDescription(label(R.string.menu_more))[0].performClick()
        capture("$prefix-track-menu")
        compose.onNodeWithText(label(R.string.playlist_remove_track)).performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.action_undo)).fetchSemanticsNodes().isNotEmpty() }
        capture("$prefix-undo")
        compose.onNodeWithText(label(R.string.action_undo)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original.first().title).fetchSemanticsNodes().isNotEmpty() }
        capture("$prefix-restored")
        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).assertIsDisplayed()
        capture("$prefix-settings")
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("тёмная")
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performImeAction()
        capture("$prefix-settings-search")
        compose.onNodeWithContentDescription(label(R.string.settings_close)).performClick()
        compose.onNodeWithText(label(R.string.nav_home)).performClick()
        val emptyHome = label(R.string.home_empty_title)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(emptyHome).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(emptyHome).assertIsDisplayed()
    }

    @Test
    fun trackInformationIsAvailableWithLargeText() {
        tracks = original.map { it.copy(codec = "flac", bitrateKbps = 950, sampleRateHz = 44100,
            bitsPerSample = 24, albumTitle = "Test album", genreName = "Electronic",
            originalFileName = "02 - Test track.flac", createdAt = "2026-11-06T10:00:00Z", hasLyrics = true) }
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(Appearance.DARK)
        shell("settings put system font_scale 1.3")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Вечерний маршрут").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Вечерний маршрут").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(label(R.string.menu_more)).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription(label(R.string.menu_more))[0].performClick()
        compose.onNodeWithText(label(R.string.track_info_title)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.track_info_audio)).performScrollTo().assertIsDisplayed()
        capture("track-information-large", seedPlayback = false)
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
        capture("player-effects-disabled", seedPlayback = false)
        compose.onNodeWithText(label(R.string.settings_player_effects)).performClick()
        compose.runOnIdle { assertTrue(container.appearance.playerEffects.value) }
    }

    @Test fun darkTheme() = review(dark = true, fontScale = 1f, prefix = "dark")
    @Test fun lightTheme() = review(dark = false, fontScale = 1f, prefix = "light")
    @Test fun largerText() = review(dark = true, fontScale = 1.3f, prefix = "large-text")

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
            val before = row.fetchSemanticsNode().boundsInRoot.top
            tab(R.string.nav_search).performClick().assertIsSelected()
            tab(R.string.nav_library).performClick().assertIsSelected()
            row.assertIsDisplayed()
            assertEquals(before, row.fetchSemanticsNode().boundsInRoot.top, 1f)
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
            runBlocking { container.downloads.add(saved, app.caimack.api.UserSettings(), active = { true }) }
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
            runBlocking { downloads.add(listOf(saved), app.caimack.api.UserSettings(), active = { true }) }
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
                downloads.add(original, app.caimack.api.UserSettings(), active = { true }) { release.await() }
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
        val screenshots = InstrumentationRegistry.getArguments().containsKey("visualPrefix")
        val songs = original.mapIndexed { index, track -> track.copy(hasCover = true, isFavorite = index == 0) }
        val featured = Artist("artist", "Электрические сны", hasImage = true)
        val recap = Recap(
            year = 2026, month = 11, listenedSeconds = 102840, plays = 482, distinctTracks = 203, distinctArtists = 74,
            previousListenedSeconds = 91000, topTracks = songs.mapIndexed { index, track -> RecapTrack(track, 32 - index * 4) },
            topArtists = listOf(RecapArtist(featured, 62, 9000)), topGenre = "Электроника",
            daySeconds = List(30) { if (it == 18) 8100L else 220L * it }, hourSeconds = List(24) { if (it > 16) 4200L else 500L },
            soundOfMonth = songs.last(), newArtists = 18, newArtistPicks = listOf(featured),
        )
        val covers = listOf(0xFF3B2461, 0xFF27594F, 0xFF8A485F).mapIndexed { index, color -> reviewCover(color.toInt(), index) }
        val audio = InstrumentationRegistry.getInstrumentation().context.assets.open("sync/tone.mp3").use { it.readBytes() }
        val previous = web.dispatcher
        val saved = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        var export: android.net.Uri? = null
        try {
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    if (path.endsWith("/cover") || path.endsWith("/image")) {
                        val index = songs.indexOfFirst { "/${it.id}/" in path }.coerceAtLeast(0)
                        return MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(Buffer().write(covers[index])).build()
                    }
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
            if (screenshots) capture("android-cover", seedPlayback = false)

            compose.onNode(isDialog()).performTouchInput {
                swipe(Offset(width * 0.8f, height * 0.55f), Offset(width * 0.23f, height * 0.55f))
            }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText(label(R.string.recap_time_eyebrow)).assertIsDisplayed()
            repeat(3) { compose.onNodeWithContentDescription(label(R.string.recap_next)).performClick() }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText(label(R.string.recap_repeat_label)).assertIsDisplayed()
            compose.onNodeWithContentDescription("${label(R.string.action_play)} ${songs[1].title}").assertIsDisplayed()
            if (screenshots) capture("android-on-repeat", seedPlayback = false)
            compose.onNodeWithText(label(R.string.recap_add_favorite)).performClick()
            compose.onNodeWithText(label(R.string.recap_favorited)).assertIsDisplayed()

            repeat(5) { compose.onNodeWithContentDescription(label(R.string.recap_next)).performClick() }
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithText("Ноябрь в цифрах").assertIsDisplayed()
            if (screenshots) capture("android-summary", seedPlayback = false)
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
            assertEquals(1080, bounds.outWidth)
            assertEquals(1920, bounds.outHeight)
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
        val captureSeason = InstrumentationRegistry.getArguments().containsKey("visualPrefix")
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
            container.appearance.setTheme(Appearance.DARK)
            container.appearance.setColorway(Colorway.Graphite)
            container.appearance.setNewYearMode(NewYearMode.Off)
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("new-year-garland").assertDoesNotExist()

            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_experimental)).performScrollTo().performClick()
            compose.onNodeWithContentDescription(label(R.string.settings_new_year)).performClick()
            compose.onNodeWithText(label(R.string.settings_new_year_on)).performClick()
            compose.onNodeWithTag("new-year-garland").assertIsDisplayed()
            assertEquals(NewYearMode.On, Appearance(context).newYearMode.value)
            assertEquals(Colorway.Graphite, Appearance(context).colorway.value)
            if (captureSeason) capture("settings", seedPlayback = false)

            compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.radio_mine)).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                (container.player.state as MutableStateFlow<PlayerState>).value = PlayerState(queue = original, index = 1)
            }
            compose.onNodeWithTag("mini-player").assertIsDisplayed()
            if (captureSeason) capture("home-dark", seedPlayback = false)
            compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
            compose.onNodeWithTag("new-year-player-frost").assertIsDisplayed()
            if (captureSeason) capture("player", seedPlayback = false)
            compose.onNodeWithContentDescription(label(R.string.player_close_full)).performClick()

            val shared = renderShareCard(
                context, ShareCardInput(original[1].title, original[1].artistName, null, null, null, emptyList(), 0f, "Caimack"),
                ShareFormat.Story, PlayerPalette, festive = true,
            )
            val vinyl = shared.getPixel(861, 620)
            assertTrue(android.graphics.Color.red(vinyl) > android.graphics.Color.blue(vinyl) + 10)
            if (captureSeason) saveCapture("share-card", shared) else shared.recycle()

            compose.runOnIdle {
                (container.player.state as MutableStateFlow<PlayerState>).value = PlayerState()
            }
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
            compose.onNode(hasText(label(R.string.settings_colorway_new_year)) and hasClickAction())
                .performScrollTo().performClick().assertIsSelected()
            compose.runOnIdle { assertEquals(Colorway.NewYear, Appearance(context).colorway.value) }
            compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
            container.appearance.setTheme(Appearance.LIGHT)
            if (captureSeason) capture("home-light")

            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_experimental)).performScrollTo().performClick()
            compose.onNodeWithContentDescription(label(R.string.settings_new_year)).performClick()
            compose.onNodeWithText(label(R.string.settings_new_year_off)).performClick()
            compose.onNodeWithTag("new-year-garland").assertDoesNotExist()
            assertEquals(Colorway.NewYear, Appearance(context).colorway.value)
            compose.onNode(hasText("В") and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
            compose.onNodeWithText(label(R.string.settings_colorway_new_year)).assertDoesNotExist()
        } finally {
            container.appearance.setNewYearMode(savedMode)
            web.dispatcher = previous
        }
    }

    @Test fun auditLibraryAndQueue() {
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(Appearance.DARK)
        InstrumentationRegistry.getArguments().getString("uxFontScale")?.toFloatOrNull()?.takeIf { it in 1f..2f }?.let {
            shell("settings put system font_scale $it")
        }
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Ночной город").fetchSemanticsNodes().isNotEmpty() }
        capture("library-saved")
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        capture("player-paused")
        compose.onNodeWithContentDescription(label(R.string.queue_title)).performClick()
        compose.onAllNodesWithText("Тепло твоих рук")[0].assertIsDisplayed()
        capture("queue-paused")
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithTag("player-artwork-scene").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).assertIsDisplayed()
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
        capture("search-artists", seedPlayback = false)
        compose.onNodeWithContentDescription(label(R.string.collection_clear_filter)).performClick()
        compose.onNodeWithContentDescription(label(R.string.search_placeholder)).assertIsDisplayed()
    }

    @Test fun favoriteCountKeepsLibraryRowsStableWhileRefreshing() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        val folderTag = "library-entry:folder:review-folder"
        val libraryTab = hasText(label(R.string.nav_library)) and hasClickAction()
        fun countLabel(count: Int) = localized.resources.getQuantityString(R.plurals.count_tracks, count, count)
        fun waitForCount(count: Int) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(countLabel(count)).fetchSemanticsNodes().isNotEmpty()
        }
        fun folderTop() = compose.onNodeWithTag(folderTag).fetchSemanticsNode().boundsInRoot.top

        val initial = CountDownLatch(1)
        val refresh = CountDownLatch(1)
        try {
            favoriteSummaryTotal = 7
            favoriteSummaryGate = initial
            compose.onNode(libraryTab).performClick()
            compose.waitUntil(10_000) { favoriteSummaryRequests.get() > 0 }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(folderTag)).fetchSemanticsNodes().isNotEmpty() }
            val beforeCount = folderTop()
            initial.countDown()
            waitForCount(7)
            assertEquals(beforeCount, folderTop(), 0.5f)

            compose.onNode(hasText(label(R.string.nav_home)) and hasClickAction()).performClick()
            val priorRequests = favoriteSummaryRequests.get()
            favoriteSummaryTotal = 8
            favoriteSummaryGate = refresh
            compose.onNode(libraryTab).performClick()
            compose.waitUntil(10_000) { favoriteSummaryRequests.get() > priorRequests }
            compose.onNodeWithText(countLabel(7)).assertIsDisplayed()
            assertEquals(beforeCount, folderTop(), 0.5f)
            refresh.countDown()
            waitForCount(8)
            assertEquals(beforeCount, folderTop(), 0.5f)
        } finally {
            initial.countDown()
            refresh.countDown()
        }
    }

    @Test fun auditSearchBrowseAndKeyboard() {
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
        capture("search-browse", seedPlayback = false)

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
        capture("search-keyboard", seedPlayback = false)
        searchInput.performImeAction()
        compose.onNode(hasText(label(R.string.nav_search)) and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.search_clear)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.genre_electronic)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun collectionCoversAndScrolledTitle() {
        val artist = "Полуночный сигнал"
        val albumTitle = "Электрические сны"
        val playlistTitle = "Вечерний маршрут"
        val songs = listOf(
            "Ночной город", "Последний трамвай", "Окна напротив", "Радиоволны", "Полоса света", "До рассвета",
            "Линии на карте", "Тихий район", "Пустой проспект", "Вниз по течению", "Точка на горизонте", "Утро",
        ).mapIndexed { index, title ->
            Track("review-$index", title, "artist", artist, albumId = "album-0", albumTitle = albumTitle,
                durationSeconds = 185 + index * 7, hasCover = true)
        }
        val album = Album("album-0", albumTitle, "artist", artist, year = 2025, trackCount = songs.size, hasCover = true)
        val playlistCover = reviewCover(0xFF385A68.toInt(), 0)
        val albumCover = reviewCover(0xFF9B593F.toInt(), 1)
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val artwork = when (path) {
                    "/api/playlists/review/cover" -> playlistCover
                    "/api/albums/album-0/cover" -> albumCover
                    else -> null
                }
                if (artwork != null) return MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "image/png").body(Buffer().write(artwork)).build()
                val body = when (path) {
                    "/api/playlists/review" -> Json.encodeToString(PlaylistDetail("review", playlistTitle,
                        description = "Музыка, чтобы выдохнуть после длинного дня", ownerId = user.id,
                        ownerName = "Редакция Caimack", hasCover = true, tracks = songs))
                    "/api/albums" -> Json.encodeToString(Paged(listOf(album), 1, 1, 60))
                    "/api/albums/album-0" -> Json.encodeToString(AlbumDetail(album.id, album.title, album.artistId,
                        album.artistName, album.year, hasCover = true, tracks = songs))
                    else -> return previous.dispatch(request)
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(Appearance.DARK)
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_library)) and hasClickAction()).performClick()
        compose.onNodeWithText(label(R.string.nav_playlists)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(playlistTitle).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(playlistTitle).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(songs.first().title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(songs.first().title).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.action_play)).assertIsDisplayed()
        val heroTitle = compose.onNode(hasText(playlistTitle) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        heroTitle.assertIsDisplayed()
        capture("playlist", seedPlayback = false)

        val trackList = hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onNode(trackList).performScrollToIndex(6)
        compose.onNodeWithText(playlistTitle).assertIsDisplayed()
        heroTitle.assertIsNotDisplayed()
        capture("playlist-scrolled", seedPlayback = false)

        compose.onNodeWithContentDescription(label(R.string.nav_back)).performClick()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        compose.onNode(hasText(label(R.string.nav_albums)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(albumTitle).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(albumTitle).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(songs.first().title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(songs.first().title).assertIsDisplayed()
        capture("album", seedPlayback = false)
    }

    @Test fun auditLandscapePlayer() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        compose.runOnIdle { (container.player.state as MutableStateFlow<PlayerState>).value = PlayerState(queue = original, index = 1) }
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        try {
            compose.runOnIdle { compose.activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            compose.waitUntil(10_000) { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            compose.onNodeWithContentDescription(label(R.string.player_next)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription(label(R.string.player_close_full)).assertIsDisplayed()
            capture("player-landscape", seedPlayback = false)
        } finally {
            compose.runOnIdle { compose.activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    @Test
    fun interfaceMatchesTheUpdatedWebClient() {
        val previous = web.dispatcher
        screenshotTracks = original.mapIndexed { index, track -> track.copy(albumId = "album-$index", hasCover = true) }
        val albums = original.mapIndexed { index, track -> Album("album-$index", track.title, track.artistId, track.artistName, trackCount = 1, hasCover = true) }
        val covers = listOf(0xFF385A68.toInt(), 0xFF9B593F.toInt(), 0xFF595B84.toInt())
            .mapIndexed { index, colour -> reviewCover(colour, index) }
        val samples = 8000 * 30
        val audio = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
            repeat(samples) { putShort(0) }
        }.array()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/stream")) {
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "audio/wav").body(Buffer().write(audio)).build()
                }
                if (request.url.encodedPath.endsWith("/cover")) {
                    val index = request.url.encodedPath.substringBeforeLast('/').substringAfterLast('-').toIntOrNull() ?: 0
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(Buffer().write(covers[index % covers.size])).build()
                }
                val body = when (request.url.encodedPath) {
                    "/api/home/feed" -> Json.encodeToString(HomeFeed(listOf(
                        HomeBlock("daily", "dailyMix", "Hero", "Lead", tracks = screenshotTracks, totalCount = 26),
                        HomeBlock("quick", "quickTiles", "QuickTiles", "Quick", tracks = screenshotTracks + screenshotTracks.first().copy(id = "fourth", title = "Длинное название вечернего концерта")),
                    )))
                    "/api/recommendations/radio" -> Json.encodeToString(RadioBatch((listOf(screenshotTracks[1]) + screenshotTracks.filterIndexed { index, _ -> index != 1 }).map { RecommendedTrack(it) }))
                    "/api/albums" -> Json.encodeToString(Paged(albums, albums.size, 1, 60))
                    else -> return previous.dispatch(request)
                }
                return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()
            }
        }
        Remote.standalone.cache.clear()
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(Appearance.DARK)
        container.appearance.setLibraryDensity(LibraryDensity.Comfortable)
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.home_daily_mix)).fetchSemanticsNodes().isNotEmpty() }
        capture("parity-home-dark")

        val radioBounds = compose.onNodeWithTag("personal-radio").fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("radio-toggle").performClick()
        compose.waitUntil(10_000) {
            compose.mainClock.advanceTimeByFrame()
            container.player.state.value.playing && !container.player.state.value.buffering
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1000)
        assertEquals(radioBounds, compose.onNodeWithTag("personal-radio").fetchSemanticsNode().boundsInRoot)
        capture("parity-radio-playing", settle = false, seedPlayback = false)
        compose.onNodeWithTag("radio-toggle").performClick()
        compose.waitUntil(5_000) { !container.player.state.value.playing }
        compose.mainClock.advanceTimeBy(1000)
        compose.onNodeWithTag("radio-toggle").performClick()
        compose.waitUntil(10_000) {
            compose.mainClock.advanceTimeByFrame()
            container.player.state.value.playing && !container.player.state.value.buffering
        }
        compose.mainClock.advanceTimeBy(1000)

        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        compose.mainClock.advanceTimeBy(110)
        capture("parity-cover-opening-110ms", settle = false, seedPlayback = false)
        compose.mainClock.advanceTimeBy(110)
        capture("parity-cover-opening-220ms", settle = false, seedPlayback = false)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText(original[1].title).assertIsDisplayed()
        val title = compose.onNodeWithText(original[1].title).fetchSemanticsNode().boundsInRoot
        val heart = compose.onNodeWithContentDescription(label(R.string.menu_like)).fetchSemanticsNode().boundsInRoot
        assertTrue("Favorite belongs to the right of the title", heart.left >= title.right)
        capture("parity-player-dark", settle = false, seedPlayback = false)
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1000)
        capture("parity-player-playing", settle = false, seedPlayback = false)
        compose.runOnIdle { container.player.pause() }
        compose.waitUntil(5_000) { !container.player.state.value.playing }
        compose.mainClock.advanceTimeBy(1000)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithContentDescription(label(R.string.player_close_full)).performClick()

        compose.onNode(hasText("В") and hasClickAction()).performClick()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("альбом")
        compose.onNodeWithText(label(R.string.view_crate)).assertDoesNotExist()
        capture("parity-layout-settings")
        compose.onNodeWithContentDescription(label(R.string.search_clear)).performClick()
        compose.onNodeWithContentDescription(label(R.string.settings_search)).performTextInput("плотность")
        compose.onNodeWithText(label(R.string.settings_appearance)).performClick()
        compose.onNodeWithText(label(R.string.settings_density_comfortable)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.settings_density_spacious)).performClick()
        assertEquals(LibraryDensity.Spacious, Appearance(context).libraryDensity.value)
        capture("parity-density-settings")
        compose.activityRule.scenario.recreate()
        compose.onNode(hasText(label(R.string.nav_search)) and hasClickAction()).performClick()
        compose.onNode(hasText(label(R.string.nav_albums)) and hasClickAction()).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(original[0].title).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label(R.string.view_grid)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.view_crate)).assertDoesNotExist()
        capture("parity-albums-grid")
        compose.onNodeWithText(label(R.string.nav_home)).performClick()
        container.appearance.setTheme(Appearance.LIGHT)
        capture("parity-home-light")
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        capture("parity-player-light")
        compose.onNodeWithContentDescription(label(R.string.player_close_full)).performClick()
        container.appearance.setTheme(Appearance.DARK)
        shell("settings put system font_scale 1.3")
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText(label(R.string.nav_home)).performClick()
        capture("parity-home-large-text")

        compose.mainClock.autoAdvance = true
        container.appearance.setColorway(Colorway.Graphite)
        shell("settings put system font_scale 1.0")
        compose.activityRule.scenario.recreate()
        compose.runOnIdle {
            container.player.play(listOf(screenshotTracks.first().copy(title = "Everlong", artistName = "Foo Fighters")), 0)
        }
        compose.waitUntil(10_000) { container.player.state.value.playing && !container.player.state.value.buffering }
        compose.mainClock.advanceTimeBy(1000)
        capture("mini-player-graphite-home", seedPlayback = false)
        compose.onNodeWithTag("mini-player-save").performClick()
        compose.waitUntil(5_000) { container.favorites.isFavorite(container.player.state.value.current!!) }
        compose.onNodeWithTag("mini-player-save").assertIsSelected()
        capture("mini-player-graphite", seedPlayback = false, componentTag = "mini-player")
        compose.onNodeWithTag("mini-player-devices").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(150)
        capture("mini-player-devices-pressed", seedPlayback = false, componentTag = "mini-player")
        compose.onNodeWithTag("mini-player-devices").performTouchInput { cancel() }
        container.appearance.setTheme(Appearance.LIGHT)
        compose.mainClock.advanceTimeBy(1000)
        capture("mini-player-light", seedPlayback = false, componentTag = "mini-player")
        container.appearance.setTheme(Appearance.DARK)
        shell("settings put system font_scale 1.5")
        compose.activityRule.scenario.recreate()
        capture("mini-player-large-text", seedPlayback = false, componentTag = "mini-player")
    }

    @Test
    fun mapIsAbsentFromAndroidNavigationAndIsNotFetched() {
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
        compose.onNodeWithText(label(R.string.nav_tracks)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.downloads_title)).assertIsDisplayed()
        capture("android-library-overview", seedPlayback = false)
        compose.onNodeWithText(label(R.string.nav_tracks)).performClick()
        compose.waitForIdle()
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

    @Test
    fun tappingAQueueRowStartsTheRemainingQueueAtThatTrack() {
        container.appearance.setLanguage("ru")
        compose.activityRule.scenario.recreate()
        serveSilentTracks()
        val queue = (0 until 24).map { original[0].copy(id = "queue-$it", title = "Queue track $it") }
        val selected = 14
        val player = container.player
        compose.runOnIdle { player.setShuffle(false); player.play(queue, 0) }
        compose.waitUntil(10_000) { player.state.value.playing && !player.state.value.buffering }
        compose.runOnIdle { player.pause() }
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        compose.onNodeWithContentDescription(label(R.string.queue_title)).performClick()
        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Queue track", substring = true)))
            .performScrollToIndex(selected - 1)
        compose.onNodeWithText(queue[selected].title).performTouchInput { click() }
        compose.waitUntil(10_000) {
            val state = player.state.value
            state.playing && !state.buffering && state.index == 0 && state.queue.map { it.id } == queue.drop(selected).map { it.id }
        }
        compose.onNode(hasText(queue[selected].title) and hasClickAction()).assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText(queue[selected + 1].title).assertIsDisplayed()
        compose.onNodeWithText(queue[selected - 1].title).assertDoesNotExist()
    }

    @Test
    fun swipingTheFullPlayerNeverFlashesAnotherSongsArtwork() {
        container.appearance.setLanguage("ru")
        container.appearance.setTheme(Appearance.DARK)
        compose.activityRule.scenario.recreate()
        serveSilentTracks()
        val previous = web.dispatcher
        val colours = listOf(android.graphics.Color.RED, android.graphics.Color.GREEN, android.graphics.Color.BLUE)
        val pictured = original.map { it.copy(hasCover = true) }
        val covers = colours.map { colour ->
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }
            java.io.ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                bitmap.recycle()
                output.toByteArray()
            }
        }
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path.endsWith("/cover")) {
                    val index = pictured.indexOfFirst { path.contains("/${it.id}/") }.coerceAtLeast(0)
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "image/png")
                        .body(Buffer().write(covers[index])).build()
                }
                return previous.dispatch(request)
            }
        }
        // All three colours are ready, including the third song that used to flash on A -> B.
        runBlocking {
            pictured.forEach { track ->
                coil3.SingletonImageLoader.get(context).execute(coil3.request.ImageRequest.Builder(context)
                    .data(container.media.cover(null, track.id, true, small = false)).size(1024).build())
            }
        }
        compose.runOnIdle { container.player.play(pictured, 0) }
        compose.waitUntil(10_000) { container.player.state.value.playing && !container.player.state.value.buffering }
        compose.runOnIdle { container.player.pause() }
        compose.waitUntil(5_000) { !container.player.state.value.playing }
        compose.onNodeWithContentDescription(label(R.string.player_open_full)).performClick()
        compose.mainClock.advanceTimeBy(1000)
        compose.waitForIdle()
        val deck = compose.onNodeWithTag("player-deck")
        val bounds = deck.fetchSemanticsNode().boundsInRoot
        val centre = compose.onNodeWithTag("player-record").fetchSemanticsNode().boundsInRoot.center - bounds.topLeft
        fun pixel() = deck.captureToImage().toPixelMap()[centre.x.toInt(), centre.y.toInt()].toArgb()
        compose.waitUntil(5_000) { pixel() == colours[0] }
        compose.mainClock.autoAdvance = false

        for ((target, direction) in listOf(1 to -1, 0 to 1, 1 to -1, 2 to -1)) {
            val outgoing = container.player.state.value.index
            deck.performTouchInput { swipe(centre, centre + Offset(direction * bounds.width * 0.30f, 0f), 300) }
            var acknowledged = false
            repeat(28) {
                compose.mainClock.advanceTimeBy(16)
                val shown = pixel()
                if (container.player.state.value.index == target) acknowledged = true
                if (acknowledged) {
                    assertEquals("The acknowledged song must own the centre on every frame", colours[target], shown)
                } else {
                    colours.indices.filter { it != target && it != outgoing }.forEach { other ->
                        assertTrue("An unrelated song flashed during the swipe", shown != colours[other])
                    }
                }
                Thread.sleep(12) // MediaController delivers its acknowledgement on the real main looper.
            }
            assertTrue("The swipe must change the queue item", acknowledged)
            assertEquals(colours[target], pixel())
        }
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun widgetAndNotificationRemainVisibleWithoutArtworkInOledTheme() {
        val previous = web.dispatcher
        val samples = 8000 * 60
        val audio = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
            repeat(samples) { putShort((kotlin.math.sin(it * 2.0 * Math.PI * 440 / 8000) * 100).toInt().toShort()) }
        }.array()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath.endsWith("/stream")) {
                MockResponse.Builder().code(200).addHeader("Content-Type", "audio/wav").body(Buffer().write(audio)).build()
            } else previous.dispatch(request)
        }
        container.appearance.setTheme(Appearance.DARK)
        container.appearance.setColorway(Colorway.Graphite)
        val track = original[1]
        val uri = checkNotNull(track.toMediaItem(container.media).mediaMetadata.artworkUri)
        assertEquals("/placeholder", uri.path)
        val artwork = checkNotNull(context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) })
        assertTrue("Missing artwork has an opaque, drawn sleeve", !artwork.sameAs(Bitmap.createBitmap(artwork.width, artwork.height, Bitmap.Config.ARGB_8888)))
        artwork.recycle()

        shell("appwidget grantbind --package ${context.packageName} --user 0")
        val host = AppWidgetHost(context, 2400)
        try {
            val manager = AppWidgetManager.getInstance(context)
            val id = host.allocateAppWidgetId()
            val component = ComponentName(context, NowPlayingWidget::class.java)
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, component))
            lateinit var widget: android.appwidget.AppWidgetHostView
            compose.runOnIdle {
                host.startListening()
                widget = host.createView(compose.activity, id, manager.getAppWidgetInfo(id))
                compose.activity.addContentView(widget, FrameLayout.LayoutParams(850, 450))
                NowPlayingWidget.show(context, track, false)
            }
            compose.waitUntil(10_000) { widget.findViewById<TextView>(R.id.widget_title)?.text == track.title }
            compose.runOnIdle {
                val drawable = checkNotNull(widget.findViewById<ImageView>(R.id.widget_art).drawable)
                val image = drawable.toBitmap()
                val colours = (0 until image.width step 8).flatMap { x -> (0 until image.height step 8).map { y -> image.getPixel(x, y) } }.toSet()
                assertTrue("Widget should show record artwork, not an empty square", colours.size > 10)
            }
            capture("oled-widget-no-cover")
            compose.runOnIdle { (widget.parent as android.view.ViewGroup).removeView(widget) }
            compose.runOnIdle { container.player.play(listOf(track), 0) }
            val notifications = context.getSystemService(NotificationManager::class.java)
            compose.waitUntil(20_000) {
                notifications.activeNotifications.any { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == track.title && it.notification.getLargeIcon() != null }
            }
            val notification = notifications.activeNotifications.first { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == track.title }.notification
            assertEquals(paletteOf(Colorway.Graphite, true).background.toArgb(), notification.color)
            assertTrue(notification.extras.getBoolean(Notification.EXTRA_COLORIZED))
            shell("cmd statusbar expand-notifications")
            Thread.sleep(500)
            capture("oled-notification-no-cover")
            shell("cmd statusbar collapse")
        } finally {
            host.stopListening()
            host.deleteHost()
            shell("appwidget revokebind --package ${context.packageName} --user 0")
        }
    }
    @Test
    fun fullPlayerUsesLightSystemIconsEvenInLightMode() {
        container.appearance.setTheme(Appearance.LIGHT)
        compose.runOnIdle {
            (container.player.state as MutableStateFlow<PlayerState>).value = PlayerState(queue = original)
        }

        fun iconsAreDark(): Boolean = compose.runOnIdle {
            val window = compose.activity.window
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars
        }

        assertTrue("Light library needs dark status icons", iconsAreDark())
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.player_open_full)).performClick()
        assertTrue("The dark artwork stage needs light status icons", !iconsAreDark())
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.player_close_full)).performClick()
        assertTrue("Closing the player restores the library's system icons", iconsAreDark())
    }


    @Test fun widgetCoverColoursFollowCurrentArtworkWithGlowDisabled() {
        val originalGlow = container.appearance.coverTone.value
        val colours = mapOf("widget-emerald" to 0xFF22835A.toInt(), "widget-violet" to 0xFFA21AC5.toInt())
        val images = colours.mapValues { (_, colour) ->
            val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }
            java.io.ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }.also { bitmap.recycle() }
        }
        val previous = web.dispatcher
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val image = images[path.substringBeforeLast("/").substringAfterLast("/")]
                if (path.endsWith("/cover") && image != null) {
                    val reply = MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(image))
                    if (path.contains("violet")) reply.bodyDelay(550, TimeUnit.MILLISECONDS)
                    return reply.build()
                }
                return previous.dispatch(request)
            }
        }
        fun song(id: String, title: String) = Track(id, title, "north", "North Pier", durationSeconds = 240, hasCover = id in colours)
        val emerald = song("widget-emerald", "After Hours")
        val violet = song("widget-violet", "Ultraviolet")
        val bare = song("widget-bare", "Unmarked Tape")
        val manager = AppWidgetManager.getInstance(context)
        val host = AppWidgetHost(context, 2473)
        shell("appwidget grantbind --package ${context.packageName} --user 0")
        try {
            val id = host.allocateAppWidgetId()
            assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(context, NowPlayingWidget::class.java)))
            lateinit var widget: android.appwidget.AppWidgetHostView
            compose.runOnIdle {
                host.startListening()
                widget = host.createView(compose.activity, id, manager.getAppWidgetInfo(id))
                val frame = FrameLayout.LayoutParams(940, 500, android.view.Gravity.CENTER)
                compose.activity.addContentView(widget, frame)
            }
            fun captureWidget(name: String) {
                if (!InstrumentationRegistry.getArguments().containsKey("visualPrefix")) return
                val bitmap = compose.runOnIdle {
                    Bitmap.createBitmap(widget.width, widget.height, Bitmap.Config.ARGB_8888).also {
                        widget.draw(Canvas(it))
                    }
                }
                saveCapture(name, bitmap)
            }
            fun fill(vararg ids: Int): List<Int?> = compose.runOnIdle {
                ids.map { widget.findViewById<android.view.View>(it)?.backgroundTintList?.defaultColor }
            }
            fun show(track: Track) {
                compose.runOnIdle { NowPlayingWidget.show(context, track, false) }
                compose.waitUntil(10_000) { widget.findViewById<TextView>(R.id.widget_title)?.text == track.title }
                Thread.sleep(750)
            }
            fun expect(track: Track, dark: Boolean) {
                val base = paletteOf(Colorway.Cover, dark)
                val tone = colours[track.id]?.let { colour -> playerBackdropTone(IntArray(64 * 64) { colour }) }
                val expected = if (tone != null) coverPalette(dark, coverPaletteSeed(tone)) else base
                val actual = fill(R.id.widget_root, R.id.widget_primary)
                assertEquals(listOf(expected.card.toArgb(), expected.action.toArgb()), actual)
            }
            container.appearance.setTheme(Appearance.LIGHT)
            container.appearance.setColorway(Colorway.Cover)
            container.appearance.setCoverTone(true)
            show(emerald)
            expect(emerald, false)
            captureWidget("widget-cover-glow-on")
            container.appearance.setCoverTone(false)
            Thread.sleep(800)
            expect(emerald, false)
            captureWidget("widget-cover-glow-off")
            compose.runOnIdle { NowPlayingWidget.show(context, violet, false) }
            show(bare)
            expect(bare, false)
            captureWidget("widget-no-cover")
            container.appearance.setTheme(Appearance.DARK)
            show(violet)
            expect(violet, true)
            captureWidget("widget-violet-dark")
        } finally {
            container.appearance.setCoverTone(originalGlow)
            host.stopListening()
            host.deleteHost()
            shell("appwidget revokebind --package ${context.packageName} --user 0")
        }
    }


}
