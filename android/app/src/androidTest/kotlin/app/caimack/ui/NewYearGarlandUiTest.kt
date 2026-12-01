// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.provider.Settings
import androidx.compose.ui.graphics.asAndroidBitmap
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
            CaimackTheme(dark = true) { NewYearGarland() }
        }
        compose.mainClock.advanceTimeByFrame()
        val garland = compose.onNodeWithTag("new-year-garland")
        val first = garland.captureToImage().asAndroidBitmap()

        compose.mainClock.advanceTimeBy(900)
        val second = garland.captureToImage().asAndroidBitmap()
        assertEquals(motionEnabled, !first.sameAs(second))
    }
}
