// SPDX-License-Identifier: AGPL-3.0-only

import { api } from "@/lib/api";
import type { RadioSessionState } from "@/lib/playback/playerTypes";
import { randomUuid } from "@/lib/randomUuid";
import type {
  QueueSignals,
  RadioMode,
  RecommendationReason,
  RecommendedTrack,
  Track,
} from "@/lib/types";
import type { PlaybackEventInput } from "@/lib/events";
import { withRadioEntry } from "./radioEntries";

export function playlistRadioContext(session: RadioSessionState | null) {
  return session?.playlistId
    ? { playlistId: session.playlistId, sessionId: session.sessionId ?? undefined }
    : {};
}

export async function loadPlaylistRadio(
  playlistId: string,
  members: Track[],
  signal?: AbortSignal,
) {
  const sessionId = randomUuid();
  const batch = await api.radio(
    { playlistId, sessionId, seedTrackId: null, exclude: [], limit: 6, radioMode: "playlist" },
    signal,
  );
  if (batch.playlistSeedCount === 0) return { status: "noAudio" } as const;

  const seedId = batch.playlistSeedCount === 1 ? batch.seedTrackId : null;
  const seed = seedId
    ? (members.find((track) => track.id === seedId) ??
      (await api.lookupTracks([seedId], signal).catch(() => []))[0])
    : undefined;
  const { tracks, reasons, signals } = mergeRadioBatch(
    seed ? [seed] : [],
    {},
    {},
    batch.tracks,
    undefined,
    "playlist",
    sessionId,
  );
  if (!seed && !tracks.length) return { status: "empty" } as const;
  const session: RadioSessionState = {
    playlistId,
    sessionId,
    mode: "playlist",
    seedTrackId: seed?.id ?? null,
    reasons,
    signals,
  };
  return { status: "ready", tracks: seed ? [seed, ...tracks] : tracks, session } as const;
}

export function radioReaction(event: PlaybackEventInput): boolean {
  return (
    event.type === "trackCompleted" ||
    event.type === "trackSkipped" ||
    event.type === "trackLiked" ||
    event.type === "trackUnliked" ||
    event.type === "trackReplayed" ||
    event.type === "trackAddedToQueue" ||
    (event.type === "trackPlayed" && !event.endReason && (event.listenedSeconds ?? 0) >= 60)
  );
}

export function radioExclusions(queue: Track[], order: number[], currentIndex: number): string[] {
  const position = order.indexOf(currentIndex);
  return order.slice(Math.max(0, position - 2)).map((index) => queue[index].id);
}

// Keep everything already traversed, the next track (possibly in a crossfade),
// and every manual queue entry. Rebuild only the remaining automatic tail.
export function radioRefreshPlan(
  queue: Track[],
  order: number[],
  currentIndex: number,
  generated: (track: Track) => boolean,
): { queue: Track[]; order: number[]; index: number } {
  const position = order.indexOf(currentIndex);
  if (position < 0) return { queue, order, index: currentIndex };
  const protectedIndices = new Set(order.slice(0, position + 2));
  const indices = queue.flatMap((track, index) =>
    protectedIndices.has(index) || !generated(track) ? [index] : [],
  );
  const remap = new Map(indices.map((index, next) => [index, next]));
  return {
    queue: indices.map((index) => queue[index]),
    order: order.filter((index) => remap.has(index)).map((index) => remap.get(index)!),
    index: remap.get(currentIndex)!,
  };
}

export function recommendationReasons(
  items: RecommendedTrack[],
): Record<string, RecommendationReason> {
  return Object.fromEntries(items.map((item) => [item.track.id, item.reason]));
}

export function queueSignals(items: RecommendedTrack[]): Record<string, QueueSignals> {
  return Object.fromEntries(
    items.filter((item) => item.signals).map((item) => [item.track.id, item.signals!]),
  );
}

export function mergeRadioBatch(
  queue: Track[],
  reasons: Record<string, RecommendationReason>,
  signals: Record<string, QueueSignals>,
  items: RecommendedTrack[],
  excluded?: ReadonlySet<string>,
  mode?: RadioMode,
  sessionId?: string,
): {
  tracks: Track[];
  reasons: Record<string, RecommendationReason>;
  signals: Record<string, QueueSignals>;
} {
  const known = new Set(excluded ?? queue.map((track) => track.id));
  const fresh = items.filter((item) => {
    if (known.has(item.track.id)) return false;
    known.add(item.track.id);
    return true;
  });

  return {
    tracks: fresh.map((item) => radioTrack(item, mode, sessionId)),
    reasons: { ...reasons, ...recommendationReasons(fresh) },
    signals: { ...signals, ...queueSignals(fresh) },
  };
}

export function radioTrack(item: RecommendedTrack, mode?: RadioMode, sessionId?: string): Track {
  const impressionId = item.signals?.impressionId;
  return mode && impressionId
    ? withRadioEntry(item.track, { trackId: item.track.id, impressionId, mode, sessionId })
    : item.track;
}

export function validRadioSession(value: unknown): value is RadioSessionState {
  if (!value || typeof value !== "object") return false;

  const candidate = value as Partial<RadioSessionState>;
  const mode = candidate.mode;
  if (mode !== "personal" && mode !== "autoplay" && mode !== "track" && mode !== "playlist")
    return false;
  if (
    candidate.manualTrackIds !== undefined &&
    (!Array.isArray(candidate.manualTrackIds) ||
      !candidate.manualTrackIds.every((id) => typeof id === "string"))
  )
    return false;
  if (
    candidate.playlistId != null &&
    (typeof candidate.playlistId !== "string" || !candidate.playlistId)
  )
    return false;
  if ((mode === "playlist") !== Boolean(candidate.playlistId)) return false;
  if (mode === "playlist" && (typeof candidate.sessionId !== "string" || !candidate.sessionId))
    return false;
  return typeof candidate.reasons === "object" && candidate.reasons !== null;
}
