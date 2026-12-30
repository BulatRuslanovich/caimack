// SPDX-License-Identifier: AGPL-3.0-only
package app.caimack.ui

import app.caimack.api.Track
import app.caimack.api.YearStory

/** Prefer distinct songs across the whole story, including every sleeve in the stack. */
internal class YearPreviews(
    story: YearStory, playlist: List<Track>, available: Set<String>?, val answer: String?,
) {
    val tracks = if (available == null) playlist else playlist.filter { it.id in available }
    val quiz = YearQuiz(story.topTracks, answer)
    val question: Track?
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
    val finale: Track?

    init {
        fun playable(track: Track) = available == null || track.id in available
        val ids = mutableSetOf<String>()
        val songs = mutableSetOf<Pair<String, String>>()
        fun reserve(track: Track) = ids.add(track.id) &&
            songs.add(track.artistName.trim().lowercase() to track.title.trim().lowercase())

        // A tie can change the winning sleeve. Never give the answer away before the quiz.
        val winner = quiz.hit.track
        reserve(winner)
        val asking = quiz.playable && answer == null
        val tied = if (quiz.playable) quiz.winners.map { it.track }.filter(::reserve).filter(::playable) else emptyList()
        val firstPlay = story.firstTrack.takeIf { playable(it) && reserve(it) }

        // The playlist may arrive during the opening. Append it so existing assignments stay put.
        val pool = (story.topTracks.map { it.track } + story.topArtists.map { it.topTrack } +
            story.topAlbums.map { it.track } + tracks).filter { playable(it) && reserve(it) }.toMutableList()
        // A short history or a partial download can run out of distinct tracks.
        // Cycle through playable songs without revealing any of the quiz winners.
        val safe = pool + listOfNotNull(firstPlay)
        val rotation = if (asking) safe else safe + listOfNotNull(winner.takeIf(::playable)) + tied
        var repeats = if (quiz.playable && safe.isNotEmpty()) safe else rotation
        var cursor = 0
        fun take(matches: (Track) -> Boolean = { true }): Track? {
            val index = pool.indexOfFirst(matches)
            return if (index >= 0) pool.removeAt(index) else null
        }
        fun background() = take() ?: if (repeats.isEmpty()) null else repeats[cursor++ % repeats.size]

        opening = background()
        val sleeves = story.topAlbums.map { album ->
            take { it.albumId == album.album.id || it.id == album.track.id }
        }
        val artistSong = story.topArtists.firstOrNull()?.let { artist ->
            take { track -> track.artistId == artist.artist.id || track.id == artist.topTrack.id ||
                track.artists?.any { it.id == artist.artist.id } == true }
        }
        first = firstPlay ?: background()
        minutes = background()
        scale = background()
        if (!asking) pool.addAll(tied)
        hit = if (asking) null else winner.takeIf(::playable) ?: background()
        repeats = rotation
        cursor = 0
        ranking = if (story.topTracks.size > 1) background() else null
        race = story.topArtists.getOrNull(1)?.let { artist -> take { it.id == artist.topTrack.id } ?: background() }
        performer = if (story.topArtists.isNotEmpty()) artistSong ?: background() else null
        records = sleeves.map { it ?: background() }
        era = if (story.decade != null || story.topGenres.isNotEmpty()) background() else null
        calendar = background()
        galaxy = if (story.galaxy.isNotEmpty()) background() else null
        finale = background()
        // Allocate last so answering the question doesn't reshuffle later slides.
        question = if (asking) take { track -> quiz.choices.none { it.track.id == track.id } } ?: background() else null
    }
}
