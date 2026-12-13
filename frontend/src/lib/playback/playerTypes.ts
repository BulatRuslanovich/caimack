// SPDX-License-Identifier: AGPL-3.0-only

import type { SleepTimer, SleepTimerChoice } from "@/lib/playback/useSleepTimer";
import type { QueueSignals, RadioFocus, RecommendationReason, Track } from "@/lib/types";
import type { RadioEntry } from "./radioEntries";
import type { RadioMode } from "@/lib/types";

export const repeatModes = ["off", "all", "one"] as const;
export type RepeatMode = (typeof repeatModes)[number];
export function nextRepeat(mode: RepeatMode): RepeatMode {
  return repeatModes[(repeatModes.indexOf(mode) + 1) % repeatModes.length];
}

export type RadioState = "idle" | "loading" | "empty" | "failed";

export interface RadioSessionState {
  seedTrackId?: string | null;
  playlistId?: string | null;
  sessionId?: string | null;
  mode: RadioMode;
  entries?: Record<string, RadioEntry>;
  focus?: RadioFocus | null;
  reasons: Record<string, RecommendationReason>;

  signals?: Record<string, QueueSignals>;
  manualTrackIds?: string[];
}

export type PlaylistRadioStatus = "started" | "noAudio" | "empty" | "unavailable";

export interface PlaybackCollection {
  kind: "album" | "playlist";
  id: string;
}

export interface PlayQueueOptions {
  shuffle?: boolean;
  collection?: PlaybackCollection;
}

export function samePlaybackCollection(
  requested: PlaybackCollection,
  current: PlaybackCollection | null | undefined,
) {
  return requested.kind === current?.kind && requested.id === current.id;
}

export interface QueueSnapshot {
  queue: Track[];
  originalRanks?: ReadonlyMap<string, number>;
  order: number[];
  index: number;
  position: number;
  radioFrom: number;
  radioSession: RadioSessionState | null;
  collection?: PlaybackCollection | null;
}

export interface PlayerState {
  queue: Track[];
  queueOrder: number[];
  currentTrack: Track | null;
  nextTrack: Track | null;
  currentIndex: number;
  isPlaying: boolean;
  buffering: boolean;
  volume: number;
  muted: boolean;
  shuffle: boolean;
  repeat: RepeatMode;
  crossfade: number;
  smartTransitions: boolean;
  normalizeVolume: boolean;
  autoplay: boolean;
  sleepTimer: SleepTimer | null;
  radio: RadioState;
  radioSession: RadioSessionState | null;
  collection: PlaybackCollection | null;
}

export interface PlayerNowPlaying {
  currentTrackId: string | null;
  currentAlbumId: string | null;
  isPlaying: boolean;
  automaticTrackIds: string[];
  collection?: PlaybackCollection | null;
}

export interface PlayerActions {
  playQueue: (tracks: Track[], startIndex?: number, options?: PlayQueueOptions) => void;
  playTrack: (track: Track, contextTracks?: Track[]) => void;
  toggle: () => void;
  pause: () => void;
  next: () => void;
  previous: () => void;
  seek: (seconds: number) => void;
  seekBy: (deltaSeconds: number) => void;
  scrubBy: (deltaSeconds: number) => void;
  holdScrub: () => void;
  commitScrub: () => void;

  getDuration: () => number;
  setVolume: (volume: number) => void;
  toggleMute: () => void;
  toggleShuffle: () => void;
  setShuffle: (enabled: boolean) => void;
  cycleRepeat: () => void;
  setCrossfade: (seconds: number) => void;
  setSmartTransitions: (enabled: boolean) => void;
  setNormalizeVolume: (enabled: boolean) => void;
  setSleepTimer: (choice: SleepTimerChoice) => void;
  setAutoplay: (enabled: boolean) => void;
  addToQueue: (track: Track) => void;
  playNext: (track: Track) => void;
  removeFromQueue: (index: number) => void;
  moveInQueue: (from: number, to: number) => void;
  clearQueue: () => void;
  jumpTo: (index: number) => void;
  patchTrack: (trackId: string, changes: Partial<Track>) => void;
  snapshotQueue: () => QueueSnapshot;
  restoreQueue: (snapshot: QueueSnapshot) => void;
  startRadio: (seedTrack?: Track | null, signal?: AbortSignal) => Promise<boolean>;
  startPlaylistRadio: (playlistId: string, members: Track[]) => Promise<PlaylistRadioStatus>;
  setRadioFocus: (focus: RadioFocus) => void;
  continueHere: () => Promise<boolean>;
}

export interface PlayerProgress {
  position: number;
  duration: number;
  buffered: number;

  getPosition: () => number;
}
