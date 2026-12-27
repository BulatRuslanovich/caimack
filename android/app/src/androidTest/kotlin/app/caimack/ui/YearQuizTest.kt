// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.caimack.CaimackApp
import app.caimack.R
import app.caimack.api.Track
import app.caimack.api.YearSong
import org.junit.Rule
import org.junit.Test

class YearQuizTest {
    @get:Rule val compose = createComposeRule()

    private fun answer(choice: String, winner: String, feedback: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = (context.applicationContext as CaimackApp).container
        val songs = listOf(62, 62, 55, 10).mapIndexed { i, plays ->
            YearSong(Track("$i", "Song $i", "artist", "Artist", durationSeconds = 120), plays, "2026-03-16")
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CaimackTheme(dark = true) {
                var answer by remember { mutableStateOf<String?>(null) }
                CompositionLocalProvider(LocalContainer provides app) {
                    HitQuiz(YearQuiz(songs, answer), answer) { answer = it }
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText(choice).performClick()
        compose.mainClock.advanceTimeBy(750)
        compose.mainClock.advanceTimeBy(700)
        compose.onNodeWithText(winner).assertIsDisplayed()
        compose.onNodeWithText(context.getString(feedback), substring = true).assertIsDisplayed()
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.recap_plays, 62, 62)).assertIsDisplayed()
        compose.onNodeWithText("Song 3").assertDoesNotExist()
    }

    @Test fun expandsTheChosenCoWinner() = answer("Song 1", "Song 1", R.string.year_right)
    @Test fun expandsALeaderAfterAnIncorrectGuess() = answer("Song 2", "Song 0", R.string.year_wrong)
}
