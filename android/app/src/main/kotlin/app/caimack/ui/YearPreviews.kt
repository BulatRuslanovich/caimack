// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.Track
import app.caimack.api.YearStory

/** Allocate each recording once, including all the sleeves behind the first record. */
internal class YearPreviews(
    story: YearStory, playlist: List<Track>, available: Set<String>?, val answer: String?,
) {
    val tracks = if (available == null) playlist else playlist.filter { it.id in available }
    val quiz = YearQuiz(story.topTracks, answer)
    val hit: Track?
    val first: Track?
    val performer: Track?
    val records: List<Track?>
    val ranking: Track?
    val race: Track?
    val opening: Track?
    val minutes: Track?
    val scale: Track?
    val era: Track?
    val calendar: Track?
    val galaxy: Track?

    init {
        fun playable(track: Track) = available == null || track.id in available
        val ids = mutableSetOf<String>()
        val songs = mutableSetOf<Pair<String, String>>()
        fun reserve(track: Track) = ids.add(track.id) &&
            songs.add(track.artistName.trim().lowercase() to track.title.trim().lowercase())

        // A tie can change the winning sleeve. Never give the answer away before the quiz.
        val winner = quiz.hit.track
        reserve(winner)
        hit = winner.takeIf { (!quiz.playable || answer != null) && playable(it) }
        val tied = if (quiz.playable) quiz.winners.map { it.track }.filter(::reserve) else emptyList()
        val runnersUp = tied.filter(::playable).iterator()
        first = story.firstTrack.takeIf { playable(it) && reserve(it) }

        // The playlist may arrive during the opening. Append it so existing assignments stay put.
        val pool = (story.topTracks.map { it.track } + story.topArtists.map { it.topTrack } +
            story.topAlbums.map { it.track } + playlist).filter { playable(it) && reserve(it) }.toMutableList()
        fun take(matches: (Track) -> Boolean = { true }): Track? {
            val index = pool.indexOfFirst(matches)
            return if (index >= 0) pool.removeAt(index) else null
        }
        fun afterQuiz() = take() ?: if (answer != null && runnersUp.hasNext()) runnersUp.next() else null
        fun record(i: Int) = story.topAlbums.getOrNull(i)?.let { album ->
            take { it.albumId == album.album.id || it.id == album.track.id }
        }

        val leadRecord = record(0)
        performer = story.topArtists.firstOrNull()?.let { artist ->
            take { track -> track.artistId == artist.artist.id || track.id == artist.topTrack.id ||
                track.artists?.any { it.id == artist.artist.id } == true }
        }
        opening = take()
        ranking = if (story.topTracks.size > 1) afterQuiz() else null
        race = if (story.topArtists.size > 1) take { it.id == story.topArtists[1].topTrack.id } ?: afterQuiz() else null
        records = story.topAlbums.indices.map { if (it == 0) leadRecord else record(it) }
        minutes = take()
        scale = take()
        era = if (story.decade != null || story.topGenres.isNotEmpty()) afterQuiz() else null
        calendar = afterQuiz()
        galaxy = if (story.galaxy.isNotEmpty()) afterQuiz() else null
    }
}
