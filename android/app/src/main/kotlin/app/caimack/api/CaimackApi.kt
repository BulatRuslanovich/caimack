// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.api

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Tag
import retrofit2.http.Url

enum class CatalogRead { NetworkOnly }

interface CaimackApi {
    @GET("api/me/listening-stats")
    suspend fun listeningStats(): ListeningOverview

    @GET("api/me/library")
    suspend fun savedLibrary(): List<LibraryItem>

    @GET("api/me/library/order")
    suspend fun libraryOrder(): Map<String, List<String>>

    @GET("api/me/library/folders")
    suspend fun libraryFolders(): List<LibraryFolder>

    @POST("api/me/library/organize")
    suspend fun organizeLibrary(@Body change: LibraryChange)

    @PUT("api/me/library/{kind}/{id}")
    suspend fun saveLibraryItem(@Path("kind") kind: String, @Path("id") id: String)

    @DELETE("api/me/library/{kind}/{id}")
    suspend fun removeLibraryItem(@Path("kind") kind: String, @Path("id") id: String)

    @POST("api/playback/connect/heartbeat")
    suspend fun connectHeartbeat(@Body heartbeat: ConnectHeartbeat)

    @PUT("api/playback/connect/state")
    suspend fun connectReport(@Body report: ConnectReport): ConnectSnapshot

    @PUT("api/playback/connect/audiobook")
    suspend fun connectBookReport(@Body report: ConnectBookReport)

    @POST("api/playback/connect/commands")
    suspend fun connectCommand(@Body request: ConnectRequest): ConnectSnapshot

    @POST("api/playback/connect/commands/{id}/ack")
    suspend fun connectAck(@Path("id") id: String, @Body ack: ConnectAck)

    @GET("api/config")
    suspend fun capabilities(): Response<ServerCapabilities>

    @GET("api/experiments/audiobooks")
    suspend fun audiobookExperiment(): Response<AudiobookExperiment>

    @POST("api/auth/login")
    suspend fun login(@Body request: LoginRequest): User

    @POST("api/auth/logout")
    suspend fun logout()

    @GET("api/auth/me")
    suspend fun me(): User

    @Headers("X-Caimack-Sync: 1")
    @GET
    suspend fun syncIdentity(@Url url: HttpUrl): retrofit2.Response<JsonObject>

    @Headers("X-Caimack-Sync: 1")
    @POST
    suspend fun syncActions(@Url url: HttpUrl, @Body batch: JsonObject): retrofit2.Response<JsonObject>

    @GET("api/tracks/{id}/lyrics")
    suspend fun lyrics(@Path("id") id: String): Response<Lyrics>

    @Headers("Cache-Control: no-cache")
    @GET("api/tracks/{id}/waveform?v=" + Waveform.VERSION)
    suspend fun waveform(@Path("id") id: String, @Query("mediaVersion") mediaVersion: String? = null): Response<Waveform>

    @POST("api/playback/signals")
    suspend fun signals(@Body batch: SignalBatch)

    @POST("api/history")
    suspend fun recordPlay(@Body entry: HistoryEntryRequest)

    @PUT("api/playback/state")
    suspend fun reportPlayback(@Body report: PlaybackStateReport): Response<Unit>

    @POST("api/recommendations/radio")
    suspend fun radio(@Body request: RadioRequest): RadioBatch

    @POST("api/recommendations/rules")
    suspend fun addTasteRule(@Body request: TasteRuleRequest): TasteRule


    @GET("api/recap")
    suspend fun recap(): Response<Recap>

    @POST("api/me/year-recap")
    suspend fun yearRecap(): YearRecap

    @GET("api/me/settings")
    suspend fun settings(): UserSettings

    @PUT("api/me/settings")
    suspend fun updateSettings(@Body changes: SettingsChanges): UserSettings

    @GET("api/home/feed")
    suspend fun homeFeed(@Query("sectionSize") sectionSize: Int = 12): HomeFeed

    @GET("api/home/mixes/{kind}")
    suspend fun homeMix(@Path("kind") kind: String, @Tag read: CatalogRead? = null): HomeMix

    @GET("api/tracks")
    suspend fun tracks(@Query("page") page: Int, @Query("pageSize") pageSize: Int, @Query("sort") sort: String = "Title", @Query("q") query: String? = null): Paged<Track>

    @GET("api/tracks/shuffle")
    suspend fun shuffleTracks(@Query("q") query: String? = null): List<Track>

    @GET("api/albums")
    suspend fun albums(@Query("page") page: Int, @Query("pageSize") pageSize: Int, @Query("q") query: String? = null): Paged<Album>

    @GET("api/albums/{id}")
    suspend fun album(@Path("id") id: String): AlbumDetail

    @GET("api/artists")
    suspend fun artists(@Query("page") page: Int, @Query("pageSize") pageSize: Int, @Query("q") query: String? = null): Paged<Artist>

    @GET("api/artists/{id}")
    suspend fun artist(@Path("id") id: String, @Query("page") page: Int = 1, @Query("pageSize") pageSize: Int = 50): ArtistDetail

    @GET("api/artists/{id}/top-tracks")
    suspend fun artistTopTracks(@Path("id") id: String, @Query("limit") limit: Int = 10): List<Track>

    @GET("api/genres")
    suspend fun genres(): List<Genre>

    @GET("api/genres/{id}/tracks")
    suspend fun genreTracks(@Path("id") id: String, @Query("page") page: Int, @Query("pageSize") pageSize: Int): Paged<Track>

    @GET("api/playlists")
    suspend fun playlists(): List<Playlist>

    @POST("api/playlists")
    suspend fun createPlaylist(@Body changes: PlaylistChanges): Playlist

    @POST("api/playlists/with-tracks")
    suspend fun createPlaylistWithTracks(@Body request: CreatePlaylistWithTracks): Playlist

    @GET("api/playlists/memberships")
    suspend fun playlistMemberships(@Query("trackId") trackId: String): List<PlaylistMembership>

    @PUT("api/playlists/{id}")
    suspend fun updatePlaylist(@Path("id") id: String, @Body changes: PlaylistChanges): Playlist

    @DELETE("api/playlists/{id}")
    suspend fun deletePlaylist(@Path("id") id: String): Response<Unit>

    @DELETE("api/playlists/{id}/tracks/{trackId}")
    suspend fun removeFromPlaylist(@Path("id") id: String, @Path("trackId") trackId: String): Response<Unit>

    @PUT("api/playlists/{id}/tracks/order")
    suspend fun reorderPlaylist(@Path("id") id: String, @Body order: AddTracksRequest): Response<Unit>

    @Multipart
    @POST("api/playlists/{id}/cover")
    suspend fun uploadPlaylistCover(@Path("id") id: String, @Part file: MultipartBody.Part): Playlist

    @DELETE("api/playlists/{id}/cover")
    suspend fun deletePlaylistCover(@Path("id") id: String): Response<Unit>

    @POST("api/tracks/lookup")
    suspend fun lookupTracks(@Body request: TrackLookup): List<Track>

    @GET("api/playlists/public")
    suspend fun publicPlaylists(): List<Playlist>

    @GET("api/playlists/{id}")
    suspend fun playlist(@Path("id") id: String, @Tag read: CatalogRead? = null): PlaylistDetail

    @POST("api/playlists/{id}/tracks")
    suspend fun addToPlaylist(@Path("id") id: String, @Body request: AddTracksRequest)

    @PUT("api/playlists/{id}/tracks/membership")
    suspend fun changePlaylistMembership(
        @Path("id") id: String,
        @Body request: PlaylistMembershipChange,
    ): PlaylistMembershipResult

    @POST("api/playlists/{id}/copy-tracks")
    suspend fun copyPlaylistTracks(@Path("id") id: String, @Body request: CopyPlaylistTracks): PlaylistMembershipResult

    @GET("api/playlists/{id}/suggestions")
    suspend fun playlistSuggestions(@Path("id") id: String): RadioBatch

    @POST("api/tracks/{id}/favorite")
    suspend fun like(@Path("id") id: String)

    @DELETE("api/tracks/{id}/favorite")
    suspend fun unlike(@Path("id") id: String)

    @GET("api/favorites")
    suspend fun favorites(@Query("page") page: Int, @Query("pageSize") pageSize: Int, @Tag read: CatalogRead? = null): Paged<Track>

    @GET("api/history/recent")
    suspend fun recentlyPlayed(@Query("page") page: Int, @Query("pageSize") pageSize: Int): Paged<Track>

    @GET("api/search")
    suspend fun search(@Query("q") query: String, @Query("limit") limit: Int = 8): SearchResults

    @GET("api/search/popular")
    suspend fun searchPopular(): SearchResults

    @GET("api/search/tracks")
    suspend fun searchTracks(@Query("q") query: String, @Query("page") page: Int, @Query("pageSize") pageSize: Int): Paged<Track>

    @GET("api/search/albums")
    suspend fun searchAlbums(@Query("q") query: String, @Query("page") page: Int, @Query("pageSize") pageSize: Int): Paged<Album>

    @GET("api/search/artists")
    suspend fun searchArtists(@Query("q") query: String, @Query("page") page: Int, @Query("pageSize") pageSize: Int): Paged<Artist>
}
