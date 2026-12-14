// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.api

import kotlinx.serialization.Serializable

@Serializable
data class User(val id: String, val username: String)

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
    val deviceName: String? = null,
    val longLived: Boolean = false,
)

@Serializable
data class Problem(val title: String? = null, val detail: String? = null)

@Serializable
data class ArtistRef(val id: String, val name: String)

@Serializable
data class Track(
    val id: String,
    val title: String,
    val artistId: String,
    val artistName: String,
    val artists: List<ArtistRef>? = null,
    val albumId: String? = null,
    val albumTitle: String? = null,
    val year: Int? = null,
    val durationSeconds: Int,
    val isFavorite: Boolean = false,
    val hasCover: Boolean = false,
    val codec: String? = null,
    val cues: TrackCues? = null,
    val key: MusicalKey? = null,
    val loudness: TrackLoudness? = null,
    val genreName: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val originalFileName: String? = null,
    val createdAt: String? = null,
    val hasLyrics: Boolean? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitsPerSample: Int? = null,
    val mediaVersion: String? = null,
)

@Serializable
data class MusicalKey(val tonic: String, val minor: Boolean, val camelot: String) {
    val name: String get() = if (minor) "${tonic}m" else tonic
}

@Serializable
data class TasteRuleRequest(val action: String, val targetType: String, val targetId: String)

@Serializable
data class TasteRule(val id: String, val action: String, val name: String)

@Serializable
data class TrackLoudness(val lufs: Double, val truePeak: Double, val range: Double? = null)

@Serializable
data class TrackCues(
    val audioStart: Double,
    val audioEnd: Double,
    val outroStart: Double,
    val bpm: Double? = null,
)

@Serializable
data class Artist(
    val id: String,
    val name: String,
    val trackCount: Int = 0,
    val hasImage: Boolean = false,
)

@Serializable
data class ArtistDetail(
    val id: String,
    val name: String,
    val hasImage: Boolean = false,
    val albums: List<Album>,
    val tracks: Paged<Track>,
)

@Serializable
data class Album(
    val id: String,
    val title: String,
    val artistId: String,
    val artistName: String,
    val year: Int? = null,
    val trackCount: Int = 0,
    val durationSeconds: Int = 0,
    val hasCover: Boolean = false,
)

@Serializable
data class AlbumDetail(
    val id: String,
    val title: String,
    val artistId: String,
    val artistName: String,
    val year: Int? = null,
    val durationSeconds: Int = 0,
    val hasCover: Boolean = false,
    val tracks: List<Track>,
)

@Serializable
data class Genre(val id: String, val name: String, val trackCount: Int = 0, val coverAlbumIds: List<String> = emptyList())

@Serializable
data class PlaylistCoverTrack(
    val id: String,
    val title: String,
    val albumId: String? = null,
    val albumTitle: String? = null,
    val hasCover: Boolean = false,
)

@Serializable
data class Playlist(
    val id: String,
    val name: String,
    val description: String? = null,
    val isPublic: Boolean = false,
    val ownerId: String? = null,
    val ownerName: String = "",
    val trackCount: Int = 0,
    val durationSeconds: Int = 0,
    val hasCover: Boolean = false,
    val coverTrackId: String? = null,
    val coverTracks: List<PlaylistCoverTrack>? = null,
    val pendingSync: Boolean = false,
)

@Serializable
data class PlaylistDetail(
    val id: String,
    val name: String,
    val description: String? = null,
    val isPublic: Boolean = false,
    val ownerId: String? = null,
    val ownerName: String = "",
    val durationSeconds: Int = 0,
    val hasCover: Boolean = false,
    val coverTrackId: String? = null,
    val tracks: List<Track>,
    val trackAddedAt: Map<String, String> = emptyMap(),
)

@Serializable
data class PlaylistMembership(val playlist: Playlist, val containsTrack: Boolean, val pendingSync: Boolean = false)

@Serializable
data class PlaylistMembershipChange(val trackIds: List<String>, val present: Boolean)

@Serializable
data class PlaylistMembershipResult(val changed: Int, val unchanged: Int, val pendingSync: Boolean = false)

@Serializable
data class CreatePlaylistWithTracks(
    val name: String,
    val description: String?,
    val isPublic: Boolean,
    val trackIds: List<String>,
    val requestId: String,
)

@Serializable
data class CopyPlaylistTracks(val destinationId: String)

@Serializable
data class Paged<T>(val items: List<T>, val total: Int, val page: Int, val pageSize: Int)

@Serializable
data class RecommendationReason(val kind: String, val subject: String? = null, val subjectId: String? = null)

@Serializable
data class HomeBlock(
    val key: String,
    val baseKey: String,
    val layout: String,
    val zone: String,
    val reason: RecommendationReason? = null,
    val tracks: List<Track>? = null,
    val albums: List<Album>? = null,
    val artists: List<Artist>? = null,
    val playlists: List<Playlist>? = null,
    val totalCount: Int? = null,
)

@Serializable
data class HomeFeed(val blocks: List<HomeBlock>)

@Serializable
data class HomeMix(val tracks: List<Track>)

@Serializable
data class SearchTopResult(
    val kind: String,
    val artist: Artist? = null,
    val album: Album? = null,
    val track: Track? = null,
    val genre: Genre? = null,
)

@Serializable
data class SearchResults(
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val genres: List<Genre> = emptyList(),
    val top: SearchTopResult? = null,
    val playlists: List<Playlist>? = null,
)

@Serializable
data class UserSettings(val quality: String = "Original")

@Serializable
data class LyricLine(
    val at: Long,
    val text: String,
    val end: Long? = null,
    val words: List<LyricWord> = emptyList(),
    val background: Boolean = false,
)

@Serializable
data class LyricWord(val at: Long, val end: Long, val text: String)

@Serializable
data class LyricsAttribution(val url: String? = null, val submitter: String? = null, val submitterUrl: String? = null)

@Serializable
data class Waveform(val peaks: List<Int> = emptyList(), val version: Int = 0) {
    companion object { const val VERSION = 4 }
}

@Serializable
data class Lyrics(
    val plain: String = "",
    val lines: List<LyricLine> = emptyList(),
    val source: String = "Embedded",
    val provider: String? = null,
    val attribution: LyricsAttribution? = null,
)

@Serializable
data class PlaybackSignal(
    val type: String,
    val trackId: String?,
    val durationSeconds: Int,
    val positionSeconds: Int? = null,
    val listenedSeconds: Int? = null,
    val occurredAt: String,
    val sessionId: String,
    val source: String? = null,
    val eventId: String? = null,
    val impressionId: String? = null,
    val attemptId: String? = null,
    val endReason: String? = null,
    val segmentId: String? = null,
    val segmentListenedMs: Int? = null,
)

@Serializable
data class SignalBatch(val events: List<PlaybackSignal>)

@Serializable
data class HistoryEntryRequest(val trackId: String, val playbackPosition: Int, val listenedSeconds: Int)

@Serializable
data class RadioRequest(
    val seedTrackId: String?,
    val exclude: List<String>,
    val sessionId: String? = null,
    val focus: String? = null,
    val playlistId: String? = null,
    val radioMode: String,
    val radioClient: String? = null,
    val transitionFromTrackId: String? = null,
)

@Serializable
data class AddTracksRequest(val trackIds: List<String>)

@Serializable
data class PlaylistChanges(val name: String, val description: String? = null, val isPublic: Boolean = false)

@Serializable
data class QueueSignals(val explore: Boolean = false, val impressionId: String? = null)

@Serializable
data class RecommendedTrack(val track: Track, val reason: RecommendationReason? = null, val signals: QueueSignals? = null)

@Serializable
data class RadioBatch(
    val tracks: List<RecommendedTrack> = emptyList(),
    @kotlinx.serialization.Transient val offline: Boolean = false,
    val seedTrackId: String? = null,
    val playlistSeedCount: Int? = null,
    val mode: String? = null,
    val sessionId: String? = null,
)

@Serializable
data class SettingsChanges(val quality: String? = null)

@Serializable
data class PlaybackStateReport(
    val deviceId: String,
    val deviceName: String,
    val trackIds: List<String>,
    val index: Int,
    val positionSeconds: Double,
    val isPlaying: Boolean,
    val shuffle: Boolean,
    val repeat: String,
)

@Serializable
data class RecapTrack(val track: Track, val plays: Int)

@Serializable
data class RecapArtist(val artist: Artist, val plays: Int, val listenedSeconds: Long)

@Serializable
data class RecapGenre(val id: String, val name: String, val share: Double)

@Serializable
data class Recap(
    val year: Int,
    val month: Int,
    val listenedSeconds: Long,
    val plays: Int,
    val distinctTracks: Int,
    val distinctArtists: Int,
    val previousListenedSeconds: Long? = null,
    val topTracks: List<RecapTrack> = emptyList(),
    val topArtists: List<RecapArtist> = emptyList(),
    val topGenre: String? = null,
    val daySeconds: List<Long> = emptyList(),
    val hourSeconds: List<Long> = emptyList(),
    val soundOfMonth: Track? = null,
    val newArtists: Int? = null,
    val newArtistPicks: List<Artist> = emptyList(),
)

internal const val TRACK_LOOKUP_LIMIT = 500

@Serializable
data class TrackLookup(val ids: List<String>)

@kotlinx.serialization.Serializable
data class ServerCapabilities(val recommendationsEnabled: Boolean = false, val version: String? = null)

@kotlinx.serialization.Serializable
data class AudiobookExperiment(val enabled: Boolean = false)

@Serializable
data class LibraryItem(
    val kind: String, val id: String, val title: String, val subtitle: String = "",
    val hasImage: Boolean = false, val coverTrackId: String? = null, val savedAt: String,
    val folderId: String? = null,
    val trackCount: Int? = null, val albumCount: Int? = null,
    val durationSeconds: Int? = null, val year: Int? = null,
    val coverTracks: List<PlaylistCoverTrack>? = null,
)

@Serializable
data class LibraryFolder(val id: String, val name: String, val parentId: String? = null, val createdAt: String)

@Serializable
data class LibraryChange(
    val operation: String, val id: String? = null, val name: String? = null,
    val folderId: String? = null, val kind: String? = null, val order: List<String>? = null,
)
