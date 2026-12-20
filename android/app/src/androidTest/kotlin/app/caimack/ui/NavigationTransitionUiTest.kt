// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NavigationTransitionUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun routeChangesKeepScreensOpaqueAndReverseDirectionOnReturn() {
        lateinit var nav: NavHostController
        val home = Color.Red
        val playlist = Color.Green
        val search = Color.Blue
        val library = Color.Yellow
        val album = Color.Cyan
        val settings = Color.Magenta
        var homeMounts = 0
        compose.setContent {
            nav = rememberNavController()
            Box(Modifier.fillMaxSize().testTag("route-viewport")) {
                val first = remember { TabPage() }
                val second = remember { TabPage() }
                val third = remember { TabPage() }
                first.Content { _, _ ->
                    DisposableEffect(Unit) {
                        homeMounts++
                        onDispose {}
                    }
                    Box(Modifier.fillMaxSize().background(home))
                }
                second.Content { _, _ -> Box(Modifier.fillMaxSize().background(search)) }
                third.Content { _, _ -> Box(Modifier.fillMaxSize().background(library)) }
                AppNavHost(nav, Modifier.fillMaxSize()) {
                    composable<HomeRoute> { first.Destination(it) }
                    composable<PlaylistRoute> { Box(Modifier.fillMaxSize().background(playlist)) }
                    composable<SearchRoute> { second.Destination(it) }
                    composable<LibraryRoute> { third.Destination(it) }
                    composable<AlbumRoute> { Box(Modifier.fillMaxSize().background(album)) }
                    composable<SettingsSectionRoute> { Box(Modifier.fillMaxSize().background(settings)) }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val viewport = compose.onNodeWithTag("route-viewport")
        fun Color.matches(other: Color) =
            abs(red - other.red) < 0.05f && abs(green - other.green) < 0.05f && abs(blue - other.blue) < 0.05f
        fun checkTransition(left: Color, right: Color, action: () -> Unit) {
            compose.runOnIdle(action)
            var sawBothScreens = false
            repeat(12) {
                compose.mainClock.advanceTimeByFrame()
                val image = viewport.captureToImage().toPixelMap()
                val row = (1..19).map { x -> image[image.width * x / 20, image.height / 2] }
                assertTrue("Screen colors blended during navigation", row.all { it.matches(left) || it.matches(right) })
                if (row.any { it.matches(left) } && row.any { it.matches(right) }) {
                    assertTrue("Expected $left on the left and $right on the right",
                        row.first().matches(left) && row.last().matches(right))
                    sawBothScreens = true
                }
            }
            assertTrue("Expected to sample a frame with both screens in view", sawBothScreens)
            compose.mainClock.advanceTimeBy(300)
        }
        checkTransition(home, playlist) { nav.navigate(PlaylistRoute("playlist")) }
        checkTransition(home, playlist) { nav.popBackStack() }
        checkTransition(home, library) { nav.openSection(LibraryRoute) }
        checkTransition(home, library) { nav.openSection(HomeRoute) }
        compose.runOnIdle { assertEquals("Home should remain composed between visits", 1, homeMounts) }

        checkTransition(home, playlist) { nav.navigate(PlaylistRoute("playlist")) }
        checkTransition(playlist, search) { nav.openSection(SearchRoute()) }
        checkTransition(playlist, search) { nav.openSection(HomeRoute) }
        checkTransition(playlist, library) { nav.openSection(LibraryRoute) }
        checkTransition(library, album) { nav.navigate(AlbumRoute("album")) }
        checkTransition(search, album) { nav.openSection(SearchRoute()) }
        checkTransition(search, album) { nav.openSection(LibraryRoute) }
        checkTransition(playlist, album) { nav.openSection(HomeRoute) }
        checkTransition(playlist, album) { nav.openSection(LibraryRoute) }
        checkTransition(album, settings) { nav.navigate(SettingsSectionRoute("appearance")) }
        checkTransition(playlist, settings) { nav.openSection(HomeRoute) }
        checkTransition(playlist, album) { nav.openSection(LibraryRoute) }
    }
}
