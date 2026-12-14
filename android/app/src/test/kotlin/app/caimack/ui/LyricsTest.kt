// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import app.caimack.api.LyricLine
import app.caimack.api.Lyrics
import app.caimack.api.LyricWord
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTest {
    @Test fun activeLineFollowsSeeksAndDuplicateOrUnsortedTimestamps() {
        for (times in listOf(emptyList(), listOf(10L, 30L, 30L, 50L), listOf(0L, 40L, 20L))) {
            val timeline = LyricTimeline(times.map { LyricLine(it, "Line") })
            for (position in listOf(0L, 30L, 50L, 20L, 9L, 10L, 1000L)) {
                assertEquals(times.indexOfLast { it <= position }, timeline.activeAt(position))
            }
        }
    }


    @Test fun clippedLyricsUseWindowRelativeSeek() {
        org.junit.Assert.assertEquals(0L, lyricSeek(100, 500, 3000))
        org.junit.Assert.assertEquals(500L, lyricSeek(1000, 500, 3000))
        org.junit.Assert.assertEquals(3000L, lyricSeek(4500, 500, 3000))
        org.junit.Assert.assertEquals(1000L, lyricSeek(1000, 0, 3000))
    }
    @Test fun oldLineOnlyResponsesRemainReadable() {
        val lyrics = Json { ignoreUnknownKeys = true }.decodeFromString<Lyrics>("""{"plain":"Hello","lines":[{"at":1000,"text":"Hello"}],"trackId":"id"}""")
        assertTrue(lyrics.lines.single().words.isEmpty())
    }

    @Test fun wordFillFollowsAudioPositionAndResetsAfterSeeking() {
        val word = LyricWord(1000, 2000, "Привет ")
        assertEquals(0f, lyricWordProgress(word, 900))
        assertEquals(.5f, lyricWordProgress(word, 1500))
        assertEquals(1f, lyricWordProgress(word, 2000))
        assertEquals(0f, lyricWordProgress(word, 500))
        assertEquals(1f, lyricWordProgress(word.copy(end = 1000), 1000))
    }
}
