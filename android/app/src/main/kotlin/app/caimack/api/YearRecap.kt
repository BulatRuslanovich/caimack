// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.api

import kotlinx.serialization.Serializable

@Serializable
data class YearRecap(val story: YearStory? = null, val playlists: List<YearPlaylist> = emptyList())

@Serializable
data class YearPlaylist(val year: Int, val id: String, val trackCount: Int, val hasCover: Boolean)

@Serializable
data class YearSong(val track: Track, val plays: Int, val firstDate: String)

@Serializable
data class YearArtist(
    val artist: Artist,
    val listenedSeconds: Long,
    val days: Int,
    val topTrack: Track,
    val monthSeconds: List<Long>,
)

@Serializable
data class YearAlbum(val album: Album, val plays: Int, val track: Track)

@Serializable
data class YearStar(val position: List<Float>, val plays: Int, val months: Int, val artist: String, val favorite: Boolean = false)

@Serializable
data class YearStory(
    val year: Int,
    val fromDate: String,
    val toDate: String,
    val firstTrack: Track,
    val firstDate: String,
    val listenedSeconds: Long,
    val distinctTracks: Int,
    val distinctArtists: Int,
    val distinctGenres: Int,
    val topTracks: List<YearSong>,
    val topArtists: List<YearArtist>,
    val topAlbums: List<YearAlbum>,
    val topGenres: List<String>,
    val decade: Int? = null,
    val listeningAge: Int? = null,
    val daySeconds: List<Long>,
    val busiestDay: String,
    val streak: Int,
    val galaxy: List<YearStar>,
) {
    fun activeMonths(): List<Int> {
        val mask = galaxy.fold(0) { all, star -> all or star.months }
        return (0..11).filter { mask and (1 shl it) != 0 }
    }
}
