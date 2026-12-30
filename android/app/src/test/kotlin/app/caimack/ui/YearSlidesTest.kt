// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.Album
import app.caimack.api.Artist
import app.caimack.api.Track
import app.caimack.api.YearAlbum
import app.caimack.api.YearArtist
import app.caimack.api.YearSong
import app.caimack.api.YearStar
import app.caimack.api.YearStory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YearSlidesTest {
    private val date = "2026-03-16"
    private val songs = (1..5).map { id ->
        YearSong(Track("$id", "Track $id", "artist", "Artist", durationSeconds = 120), 62, date)
    }

    private fun story(count: Int) = YearStory(
        2026, date, date, songs.first().track, date, 900, count, 1, 0,
        songs.take(count), emptyList(), emptyList(), emptyList(),
        daySeconds = listOf(900), busiestDay = date, streak = 1, galaxy = emptyList(),
    )

    private fun slides(count: Int, answer: String? = null): List<RecapSlide> {
        val story = story(count)
        return yearSlides(story, null, YearPreviews(story, emptyList(), null, answer), {}, 0, {}, {})
    }

    @Test fun noRecordingRepeatsAcrossSlidesOrRecordsEvenWhenTheArtistAndAlbumShareTheHit() {
        val tracks = (1..25).map { id ->
            Track("$id", "Song $id", "artist", "Artist", albumId = if (id % 2 == 0) "b" else "a", durationSeconds = 120)
        }
        val hit = tracks.first()
        val data = story(5).copy(
            topTracks = tracks.take(5).mapIndexed { i, t -> YearSong(t, 50 - i, date) },
            firstTrack = tracks[1],
            topArtists = listOf(hit, tracks[1]).map { YearArtist(Artist(it.artistId, it.artistName), 600, 3, it, emptyList()) },
            topAlbums = tracks.take(2).map { YearAlbum(Album(it.albumId!!, "Album", "artist", "Artist"), 60, it) },
            decade = 2020, galaxy = listOf(YearStar(listOf(0f, 0f, 0f), 1, 1, "Artist")),
        )
        val duplicate = hit.copy(id = "copy", title = " SONG 1 ")
        val music = YearPreviews(data, listOf(duplicate) + tracks, null, "1")
        val deck = yearSlides(data, null, music, {}, 0, {}, {})
        val clips = deck.mapNotNull { it.preview } + music.records.drop(1).filterNotNull()
        assertEquals(14, clips.size)
        assertEquals(clips.size, clips.distinctBy { it.id }.size)
        assertFalse(duplicate in clips)
        assertEquals(hit, deck[4].preview)
        assertEquals(tracks[1], deck[1].preview)
        assertEquals(listOf("a", "b"), music.records.map { it?.albumId })
        val asking = YearPreviews(data, tracks, null, null)
        val question = yearSlides(data, null, asking, {}, 0, {}, {})
        assertTrue(question.all { it.preview != null })
        assertFalse(asking.question in clips)
        assertFalse(asking.quiz.choices.any { it.track == asking.question })
        assertEquals(YearPreviews(data, emptyList(), null, null).opening, music.opening)
        assertEquals(question.map { it.preview }.drop(5), deck.map { it.preview }.drop(5))
    }

    @Test fun limitedDownloadsCoverEverySlideAndSleeveWithoutLeakingTheAnswer() {
        val data = story(5).copy(
            topTracks = songs.mapIndexed { i, song -> song.copy(plays = 50 - i) },
            topArtists = listOf(YearArtist(Artist("artist", "Artist"), 600, 3, songs[0].track, emptyList())),
            topAlbums = songs.take(2).map { YearAlbum(Album(it.track.id, "Album", "artist", "Artist"), 60, it.track) },
        )
        val tracks = songs.map { it.track }
        val available = setOf("1", "3")
        val asking = YearPreviews(data, tracks, available, null)
        assertTrue(yearSlides(data, null, asking, {}, 0, {}, {}).all { it.preview?.id == "3" })
        assertTrue(asking.records.all { it?.id == "3" })
        val local = YearPreviews(data, tracks, available, "1")
        val deck = yearSlides(data, null, local, {}, 0, {}, {})
        assertTrue(deck.all { it.preview?.id in available })
        assertEquals("1", deck[4].preview?.id)
        assertEquals(tracks.filter { it.id in available }, local.tracks)

        val offline = YearPreviews(data, tracks, emptySet(), "1")
        assertTrue(yearSlides(data, null, offline, {}, 0, {}, {}).all { it.preview == null })
    }

    @Test fun quizRevealsAnyTiedLeaderInPlaceThenGoesStraightToTheRanking() {
        assertEquals(5, YearQuiz(songs, null).choices.size)
        val question = slides(5)
        assertTrue(question[4].waitForAnswer)
        assertNull(question[4].preview)
        for (song in songs) {
            val answered = slides(5, song.track.id)
            assertEquals(question.size, answered.size)
            assertFalse(answered[4].waitForAnswer)
            assertEquals(song.track, answered[4].preview)
            assertEquals(RecapScene.Mint, answered[5].scene)
            assertTrue(answered[5].preview != answered[4].preview)
        }
    }

    @Test fun shortHistoriesGoStraightToTheSong() {
        assertTrue(slides(1).all { it.preview == songs.first().track })
        for (count in 1..3) {
            val slide = slides(count)[4]
            assertFalse(slide.waitForAnswer)
            assertEquals(songs.first().track, slide.preview)
        }
        assertTrue(slides(4)[4].waitForAnswer)
    }
}
