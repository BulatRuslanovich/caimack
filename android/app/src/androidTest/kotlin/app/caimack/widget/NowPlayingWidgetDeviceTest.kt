// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.widget

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.api.Track
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise RemoteViews through the system widget service, including launcher reapply. */
class NowPlayingWidgetDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun widgetNavigationDirectionSurvivesDuplicatePlaybackEvents() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(context.packageName.endsWith(".uitest"))
        val prefs = context.getSharedPreferences("widget", 0)
        fun track(id: String) = Track(id, id, "artist", "Artist", durationSeconds = 180)
        instrumentation.runOnMainSync {
            NowPlayingWidget.show(context, track("two"), true)
            NowPlayingWidget.navigation(context, previous = true)
            NowPlayingWidget.show(context, track("one"), true)
            assertTrue("Previous button must select the reverse layout", prefs.getBoolean("reverse", false))
            NowPlayingWidget.show(context, track("one"), false)
            NowPlayingWidget.show(context, track("one"), true)
            assertTrue("Buffering/playback events must retain the pending transition direction", prefs.getBoolean("reverse", false))
            NowPlayingWidget.navigation(context, previous = false)
            NowPlayingWidget.show(context, track("two"), true)
            assertFalse(prefs.getBoolean("reverse", true))
            prefs.edit().clear().apply()
        }
    }

    @Test fun widgetsReceiveTrackChangesAndProgress() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("Never run widget tests in the user's installed package", context.packageName.endsWith(".uitest"))
        val manager = AppWidgetManager.getInstance(context)
        val host = AppWidgetHost(context, 7301)
        val prefs = context.getSharedPreferences("widget", 0)
        val ids = mutableListOf<Int>()
        val widgets = mutableListOf<AppWidgetHostView>()
        lateinit var root: LinearLayout
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun options(width: Int, height: Int) = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
        }
        fun publish(track: String = "one") {
            prefs.edit().putString("track", track).putString("title", if (track == "one") "Тёплый свет" else "Новая волна")
                .putString("artist", "Caimack Ensemble").putString("art_name", track)
                .remove("cover").putBoolean("playing", true).apply()
            NowPlayingWidget.refresh(context)
        }
        fun awaitState(check: () -> Boolean) {
            compose.waitUntil(10_000) {
                var result = false
                instrumentation.runOnMainSync {
                    root.measure(View.MeasureSpec.makeMeasureSpec(dp(390), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(dp(700), View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    result = check()
                }
                result
            }
        }
        fun widget(index: Int, id: Int): View = widgets[index].findViewById(id)
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.BIND_APPWIDGET")
            instrumentation.runOnMainSync {
                root = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
                compose.activity.setContentView(root)
                host.startListening()
                listOf(
                    Triple(NowPlayingWidget::class.java, 340, 60),
                    Triple(NowPlayingWidget::class.java, 340, 160),
                    Triple(RecordWidget::class.java, 170, 170),
                ).forEach { (provider, width, height) ->
                    val id = host.allocateAppWidgetId().also { ids += it }
                    assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(context, provider), options(width, height)))
                    val info = manager.getAppWidgetInfo(id)
                    val view = host.createView(context, id, info)
                    view.setPadding(0, 0, 0, 0)
                    root.addView(view, LinearLayout.LayoutParams(dp(width), dp(height)).apply { bottomMargin = dp(20) })
                    widgets += view
                }
                publish()
            }
            awaitState { widgets.all { it.findViewById<TextView>(R.id.widget_title)?.text == "Тёплый свет" } }
            instrumentation.runOnMainSync {
                assertTrue(widget(2, R.id.widget_art).hasOnClickListeners())
                assertTrue(widget(2, R.id.widget_previous).hasOnClickListeners())
                assertTrue(widget(2, R.id.widget_secondary).hasOnClickListeners())
                publish("two")
            }
            awaitState { widgets.all { it.findViewById<TextView>(R.id.widget_title)?.text == "Новая волна" } }
            instrumentation.runOnMainSync {
                NowPlayingWidget.progress(context, 45_000, 180_000)
            }
            awaitState { widgets[0].findViewById<android.widget.ProgressBar>(R.id.widget_progress).progress == 250 }
            instrumentation.runOnMainSync {
                assertEquals(250, widgets[1].findViewById<android.widget.ProgressBar>(R.id.widget_progress).progress)
            }
        } finally {
            instrumentation.runOnMainSync {
                host.stopListening()
                ids.forEach(host::deleteAppWidgetId)
                prefs.edit().clear().apply()
            }
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
    }
}
