// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import org.junit.Rule
import org.junit.Test

class RecapGestureTest {
    @get:Rule val compose = createComposeRule()

    private fun start() {
        compose.mainClock.autoAdvance = false
        val slides = listOf("quiz", "hit", "next").map { name ->
            RecapSlide(RecapScene.Year, durationMs = 1800, waitForAnswer = name == "quiz") {
                Box(Modifier.fillMaxWidth().height(100.dp).testTag(name))
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as CaimackApp).container
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides app) {
                CaimackTheme(dark = true) { StoryPlayer(slides, onClose = {}) }
            }
        }
        compose.mainClock.advanceTimeBy(500)
    }

    @Test fun tapAtRightEdgeThenTapOnCoverDoesNotLeaveStoryOnHold() {
        start()
        compose.onNodeWithTag("quiz").performTouchInput { click(centerRight) }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithTag("hit").assertIsDisplayed().performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(2100)
        compose.onNodeWithTag("next").assertIsDisplayed()
    }

    @Test fun holdingPausesUntilFingerIsLifted() {
        start()
        compose.onNodeWithTag("quiz").performTouchInput { click(centerRight) }
        compose.mainClock.advanceTimeBy(500)
        val hit = compose.onNodeWithTag("hit")
        hit.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(2500)
        hit.assertIsDisplayed().performTouchInput { up() }
        compose.mainClock.advanceTimeBy(2100)
        compose.onNodeWithTag("next").assertIsDisplayed()
    }
}
