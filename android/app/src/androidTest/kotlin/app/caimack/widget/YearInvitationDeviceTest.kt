// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.widget

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.view.View
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.YearRecaps
import app.caimack.api.Track
import app.caimack.api.User
import app.caimack.api.YearRecap
import app.caimack.api.YearSong
import app.caimack.api.YearStory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class YearInvitationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun onlyOpeningFromTheLauncherRestoresEverySize() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".uitest"))
        val app = (context.applicationContext as CaimackApp).container
        val oldPolicy = app.connectionPreferences.allowLocalHttp.value
        val manager = AppWidgetManager.getInstance(context)
        val host = AppWidgetHost(context, 7306)
        val widgets = mutableListOf<AppWidgetHostView>()
        val track = Track("first", "Song", "artist", "Artist", durationSeconds = 120)
        val day = "2026-12-01"
        val story = YearStory(2026, day, day, track, day, 90, 1, 1, 0,
            listOf(YearSong(track, 1, day)), emptyList(), emptyList(), emptyList(),
            daySeconds = listOf(90), busiestDay = day, streak = 1, galaxy = emptyList())
        val web = MockWebServer()
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = when (request.url.encodedPath) {
                    "/api/auth/login", "/api/auth/me" -> Json.encodeToString(User("widget-year", "Listener"))
                    "/api/config" -> """{"recommendationsEnabled":false}"""
                    "/api/home/feed" -> """{"blocks":[]}"""
                    "/api/me/settings" -> "{}"
                    "/api/me/year-recap" -> Json.encodeToString(YearRecap(story))
                    "/api/auth/logout" -> return MockResponse.Builder().code(204).build()
                    else -> return MockResponse.Builder().code(404).build()
                }
                return MockResponse.Builder().addHeader("Content-Type","application/json").body(json).build()
            }
        }
        fun awaitViews(id: Int) = compose.waitUntil(10_000) {
            var ready = false
            instrumentation.runOnMainSync { ready = widgets.all { it.findViewById<View>(id) != null } }
            ready
        }

        try {
            web.start()
            app.connectionPreferences.setAllowLocalHttp(true)
            runBlocking { assertNull(app.session.login(web.url("/").toString(), "Listener", "fixture")) }
            compose.waitUntil(10_000) { app.years.invitation() != null }
            val key = checkNotNull(app.years.invitation()?.invitation)
            instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.BIND_APPWIDGET")
            instrumentation.runOnMainSync {
                host.startListening()
                listOf(330 to 60, 330 to 150, 330 to 235, 155 to 155).forEach { (w, h) ->
                    val provider = if (w == h) RecordWidget::class.java else NowPlayingWidget::class.java
                    val id = host.allocateAppWidgetId()
                    val options = Bundle().apply {
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h)
                        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                    }
                    assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(context, provider), options))
                    widgets += host.createView(context, id, manager.getAppWidgetInfo(id))
                }
            }
            NowPlayingWidget.refresh(context)
            awaitViews(android.R.id.background)
            app.years.open.value = YearRecaps.HOME
            compose.waitForIdle()
            app.years.open.value = null
            compose.waitForIdle()
            assertEquals(key, app.years.invitation()?.invitation)
            NowPlayingWidget.progress(context, 1_000, 20_000)
            awaitViews(android.R.id.background)
            instrumentation.runOnMainSync {
                assertTrue(widgets[1].findViewById<View>(android.R.id.background).performClick())
            }
            compose.waitUntil(10_000) { app.years.invitation() == null }
            assertEquals(key, app.years.open.value)
            awaitViews(R.id.widget_title)
        } finally {
            app.years.open.value = null
            instrumentation.runOnMainSync { host.stopListening(); host.deleteHost() }
            instrumentation.uiAutomation.dropShellPermissionIdentity()
            runBlocking { app.session.logout() }
            app.connectionPreferences.setAllowLocalHttp(oldPolicy)
            web.close()
        }
    }
}
