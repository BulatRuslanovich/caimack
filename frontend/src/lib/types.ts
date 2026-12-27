// SPDX-License-Identifier: AGPL-3.0-only

export interface ArtistRef {
  id: string;
  name: string;
}

export interface TrackCues {
  audioStart: number;
  audioEnd: number;
  outroStart: number;
  bpm?: number | null;
}

export interface MusicalKey {
  tonic: string;
  minor: boolean;
  camelot: string;
}

export interface TrackLoudness {
  lufs: number;
  truePeak: number;
  range?: number | null;
}

export interface Track {
  id: string;
  mediaVersion?: string;
  title: string;
  artistId: string;
  artistName: string;
  artists?: ArtistRef[] | null;
  albumId?: string | null;
  albumTitle?: string | null;
  genreName?: string | null;
  trackNumber?: number | null;
  discNumber?: number | null;
  year?: number | null;
  durationSeconds: number;
  originalFileName: string;
  isFavorite: boolean;
  hasCover: boolean;
  hasLyrics: boolean;
  createdAt: string;
  codec?: string | null;
  bitrateKbps?: number | null;
  sampleRateHz?: number | null;
  bitsPerSample?: number | null;
  cues?: TrackCues | null;
  key?: MusicalKey | null;
  loudness?: TrackLoudness | null;
}

export interface DuplicateGroup {
  tracks: Track[];
  similarity?: number | null;
}

export interface DuplicateReport {
  groups: DuplicateGroup[];
  comparedTracks: number;
  totalTracks: number;
}

export interface MapPoint {
  id: string;
  x: number;
  y: number;
  z?: number;
  title: string;
  artist: string;
  albumId?: string | null;
  hasCover: boolean;
  genre?: string | null;
  plays: number;
}

export type MapProjection = "2d" | "3d";

export interface LibraryMap {
  deferredReason?: "tooLarge";
  points: MapPoint[];
  totalTracks: number;
  updating?: boolean;
}

export interface Artist {
  id: string;
  name: string;
  albumCount: number;
  trackCount: number;
  hasImage: boolean;
}

export type ArtistDetail = Omit<Artist, "albumCount" | "trackCount"> & {
  albums: Album[];
  tracks: Paged<Track>;
  genres: string[];
};

export interface Album {
  id: string;
  title: string;
  artistId: string;
  artistName: string;
  year?: number | null;
  trackCount: number;
  durationSeconds: number;
  hasCover: boolean;
  createdAt: string;
}

export type AlbumDetail = Omit<Album, "trackCount" | "createdAt"> & {
  tracks: Track[];
  genres: string[];
};

export interface Genre {
  id: string;
  name: string;
  trackCount: number;
  coverAlbumIds: string[];
}

export type CoverTrack = Pick<Track, "id" | "title" | "albumId" | "albumTitle" | "hasCover">;

export interface Playlist {
  id: string;
  name: string;
  description?: string | null;
  isPublic: boolean;
  ownerId: string;
  ownerName: string;
  trackCount: number;
  durationSeconds: number;
  hasCover: boolean;
  coverTrackId?: string | null;
  coverTracks?: CoverTrack[];
  createdAt: string;
  updatedAt: string;
}

export type PlaylistDetail = Omit<Playlist, "trackCount" | "coverTracks"> & {
  tracks: Track[];
  trackAddedAt?: Record<string, string>;
};

export interface PlaylistMembership {
  playlist: Playlist;
  containsTrack: boolean;
}

export interface PlaylistTrackChanges {
  changed: number;
  unchanged: number;
}

export interface SearchTopResult {
  kind: "Artist" | "Album" | "Track" | "Genre";
  artist?: Artist | null;
  album?: Album | null;
  track?: Track | null;
  genre?: Genre | null;
}

export interface SearchResults {
  artists: Artist[];
  albums: Album[];
  tracks: Track[];
  genres: Genre[];
  top?: SearchTopResult | null;
}

export type SearchPopular = Pick<SearchResults, "tracks" | "albums" | "artists">;

export interface HistoryEntry {
  id: string;
  track: Track;
  playedAt: string;
  playbackPosition: number;
}

export interface LibraryStats {
  trackCount: number;
  albumCount: number;
  totalDurationSeconds: number;
  totalBytes: number;
  freeBytes: number;
  favoriteCount: number;
}

export interface LibraryOverview {
  stats: LibraryStats;
  recentTracks: Track[];
  recentAlbums: Album[];
  recentArtists: Artist[];
  topGenres: Genre[];
}

export interface Paged<T> {
  items: T[];
  total: number;
  page: number;
  pageSize: number;
  totalPages: number;
}

export type PageParams = { page?: number; pageSize?: number };

export type TrackSort =
  "Title" | "Recent" | "Artist" | "Album" | "Bpm" | "Key" | "Loudness" | "Duration" | "Year";

export type SortDirection = "asc" | "desc";

export type TrackListParams = PageParams &
  TrackFilter & { sort?: TrackSort; direction?: SortDirection; q?: string };

export type TrackFilter = {
  bpmMin?: number;
  bpmMax?: number;
  key?: string;
};

export interface LyricLine {
  at: number;
  text: string;
  end?: number;
  words?: LyricWord[];
  background?: boolean;
}

export interface LyricWord {
  at: number;
  end: number;
  text: string;
}

export interface Lyrics {
  trackId: string;
  plain: string;
  lines: LyricLine[];
  source: "Embedded" | "Manual" | "Provider";
  provider?: string | null;
  originalLyrics?: string | null;
  syncType?: "plain" | "line" | "word" | "syllable";
  attribution?: { url?: string; submitter?: string; submitterUrl?: string } | null;
}

export interface HomeBlock {
  key: string;
  baseKey: string;
  layout: "Shelf" | "Hero" | "Tile" | "QuickTiles" | "Grid" | "Chart" | "Circles";
  zone: "Lead" | "Quick" | "Browse";
  reason?: RecommendationReason | null;
  tracks?: Track[] | null;
  albums?: Album[] | null;
  artists?: Artist[] | null;
  playlists?: Playlist[] | null;
  totalCount?: number | null;
}

export interface HomeFeed {
  blocks: HomeBlock[];
  stats: LibraryStats;
}

export type HomeMixSlug = "daily" | "new" | "top";

export interface HomeMix {
  tracks: Track[];
}

export interface RecommendationReason {
  kind: string;
  subject?: string | null;
  subjectId?: string | null;
}

export interface QueueSignals {
  explore: boolean;
  impressionId?: string;
}

export type RadioMode = "personal" | "autoplay" | "track" | "playlist";

export interface ExactRadioStats {
  mode: RadioMode;
  client: string;
  position: number;
  policyVersion: number;
  modelVersion: number | null;
  offered: number;
  queued: number;
  started: number;
  measured: number;
  finished: number;
  earlySkips: number;
  pending: number;
  unplayed: number;
  listenedSeconds: number;
}

export interface RecommendedTrack {
  track: Track;
  reason: RecommendationReason;
  signals?: QueueSignals | null;
}

export interface Recap {
  year: number;
  month: number;
  listenedSeconds: number;
  plays: number;
  distinctTracks: number;
  distinctArtists: number;
  previousListenedSeconds?: number | null;
  topTracks: { track: Track; plays: number }[];
  topArtists: { artist: Artist; plays: number; listenedSeconds: number }[];
  topGenre?: string | null;
  daySeconds: number[];
  hourSeconds: number[];
  soundOfMonth?: Track | null;
  newArtists?: number | null;
  newArtistPicks: Artist[];
}

export interface YearSong {
  track: Track;
  plays: number;
  firstDate: string;
}

export interface YearStory {
  year: number;
  fromDate: string;
  toDate: string;
  firstTrack: Track;
  firstDate: string;
  listenedSeconds: number;
  distinctTracks: number;
  distinctArtists: number;
  distinctGenres: number;
  topTracks: YearSong[];
  topArtists: {
    artist: Artist;
    listenedSeconds: number;
    days: number;
    topTrack: Track;
    monthSeconds: number[];
  }[];
  topAlbums: { album: Album; plays: number; track: Track }[];
  topGenres: string[];
  decade: number | null;
  listeningAge: number | null;
  daySeconds: number[];
  busiestDay: string;
  streak: number;
  galaxy: {
    position: [number, number, number];
    plays: number;
    months: number;
    artist: string;
    favorite: boolean;
  }[];
}

export interface YearRecap {
  story: YearStory | null;
  playlists: { year: number; id: string; trackCount: number; hasCover: boolean }[];
}

export interface ListeningOverview {
  updatedAt: string | null;
  timeZone: string;
  retentionDays: number;
  weeks: ListeningWeek[];
}

export interface ListeningWeek {
  startDate: string;
  endDate: string;
  current: boolean;
  listenedSeconds: number;
  plays: number;
  distinctTracks: number;
  distinctArtists: number;
  previousListenedSeconds: number | null;
  daySeconds: number[];
  topTracks: {
    track: Track;
    plays: number;
    listenedSeconds: number;
    previousRank: number | null;
    weeksInTop5: number;
  }[];
  topArtists: {
    artist: Artist;
    plays: number;
    listenedSeconds: number;
    previousRank: number | null;
    weeksInTop5: number;
  }[];
  decade: number | null;
  decadeShare: number | null;
  artistShare: number | null;
}

export interface RecommendationStats {
  days: number;
  exactRadio: ExactRadioStats[];
}

export interface AccountSession {
  id: string;
  deviceName?: string | null;
  userAgent?: string | null;
  ip?: string | null;
  longLived: boolean;
  signedInAt: string;
  lastUsedAt: string;
  current: boolean;
}

export interface SignInRecord {
  method: "password" | "invitation";
  success: boolean;
  reason?: string | null;
  ip?: string | null;
  userAgent?: string | null;
  deviceName?: string | null;
  occurredAt: string;
}

export interface Invitation {
  id: string;
  isAdmin: boolean;
  createdBy?: string | null;
  createdAt: string;
  expiresAt: string;
  usedAt?: string | null;
  usedBy?: string | null;
}

export interface CreatedInvitation {
  id: string;
  token: string;
  expiresAt: string;
}

export type RadioFocus = "closer" | "balanced" | "wider";

export type TasteRuleAction = "block" | "downrank" | "cooldown";

export type TasteRuleTarget = "track" | "artist" | "album" | "genre";

export interface TasteRule {
  id: string;
  action: TasteRuleAction;
  targetType: TasteRuleTarget;
  targetId: string;
  name: string;
  artistName?: string | null;
  until?: string | null;
  createdAt: string;
}

export interface RadioBatch {
  tracks: RecommendedTrack[];
  seedTrackId?: string | null;
  playlistSeedCount?: number | null;
}

export interface PlayingElsewhere {
  deviceId: string;
  deviceName: string;
  track: Track;
  positionSeconds: number;
  isPlaying: boolean;
  reportedAt: string;
}

export interface PlaybackHandoff {
  deviceId: string;
  deviceName: string;
  tracks: Track[];
  index: number;
  positionSeconds: number;
  shuffle: boolean;
  repeat: "off" | "all" | "one";
}

export interface PlaybackStateReport {
  deviceId: string;
  deviceName: string;
  trackIds: string[];
  index: number;
  positionSeconds: number;
  isPlaying: boolean;
  shuffle: boolean;
  repeat: "off" | "all" | "one";
}

export interface User {
  id: string;
  username: string;
  isAdmin: boolean;
}

export interface AdminUser extends User {
  isActive: boolean;
  createdAt: string;
}

export interface ClientConfig {
  version?: string;
  maxUploadBytes: number;
  maxImageUploadBytes: number;
  accessTokenMinutes: number;
  recommendationsEnabled?: boolean;
  integrations?: string[];
}

export type AudioQuality = "Low" | "Normal" | "Original";

export interface UserSettings {
  disableAutoTransfer?: boolean;
  quality: AudioQuality;
  timeZone: string;
}

export interface UploadResult {
  uploaded: Track[];
  failed: {
    fileName: string;
    reason: string;
    code?: "invalidFile" | "tooLarge" | "conflict" | "internal" | "outcomeUnknown";
  }[];
  /** Committed tracks whose details could not be loaded. */
  acceptedTrackIds?: string[];
}

export interface UploadProgress {
  percent: number;
  fileIndex: number;
  fileCount: number;
  fileName: string;
}

export interface BulkDeleteResult {
  deleted: number;
  missing: string[];
}

export interface UploadProbeFile {
  fileName: string;
  contentHash?: string;
  title?: string;
  artist?: string;
  durationSeconds?: number;
}

export type UploadProbeVerdict = "New" | "Duplicate" | "PossibleMatch";

export type UploadProbeBasis = "None" | "Tags" | "Hash" | "HashAndTags";

export interface UploadProbeResult {
  files: {
    fileName: string;
    verdict: UploadProbeVerdict;
    basis: UploadProbeBasis;
    match?: Track;
  }[];
}

export interface LibraryScanProblem {
  path: string;
  reason: string;
}

export interface LibraryScan {
  configured: boolean;
  running: boolean;
  startedAt?: string | null;
  finishedAt?: string | null;
  files: number;
  checked: number;
  added: number;
  moved: number;
  renamed: number;
  exported: number;
  updated: number;
  skipped: number;
  failed: number;
  missing: number;
  removed: number;
  unsupported: number;
  problems: LibraryScanProblem[];
}

export type LibraryKind = "album" | "artist" | "playlist";
export interface LibraryItem {
  kind: LibraryKind;
  id: string;
  title: string;
  subtitle: string;
  hasImage: boolean;
  coverTrackId: string | null;
  coverTracks?: CoverTrack[];
  savedAt: string;
  folderId: string | null;
  trackCount?: number;
  albumCount?: number;
  durationSeconds?: number;
  year?: number | null;
}

export interface LibraryFolder {
  id: string;
  name: string;
  parentId: string | null;
  createdAt: string;
}
export type LibraryChange =
  | { operation: "reorder"; folderId: string | null; order: string[] }
  | { operation: "create"; id: string; name: string; folderId: string | null }
  | { operation: "rename"; id: string; name: string }
  | { operation: "moveFolder"; id: string; folderId: string | null }
  | { operation: "delete"; id: string }
  | { operation: "moveItem"; id: string; kind: LibraryKind; folderId: string | null };
