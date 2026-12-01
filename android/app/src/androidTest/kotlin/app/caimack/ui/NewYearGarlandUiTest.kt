// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NewYearGarlandUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun brightnessChangesOnlyWhenSystemMotionIsEnabled() {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val motionEnabled = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CaimackTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { NewYearGarland() }
            }
        }
        compose.mainClock.advanceTimeBy(64)
        val garland = compose.onNodeWithTag("new-year-garland").assertIsDisplayed()
        val first = garland.captureToImage().asAndroidBitmap()

        compose.mainClock.advanceTimeBy(900)
        val second = garland.captureToImage().asAndroidBitmap()
        assertEquals(motionEnabled, !first.sameAs(second))
    }
}
