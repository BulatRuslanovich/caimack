// SPDX-License-Identifier: AGPL-3.0-only

import type { Track } from "@/lib/types";

// Only fields needed for identity, playback and rendering. Older queues may lack
// cover flags, timestamps, file metadata and the list of additional artists.
export function isPlaybackTrack(value: unknown): value is Track {
  if (!value || typeof value !== "object") return false;
  const track = value as Partial<Track>;
  return (
    typeof track.id === "string" &&
    track.id.length > 0 &&
    typeof track.title === "string" &&
    typeof track.artistId === "string" &&
    typeof track.artistName === "string" &&
    typeof track.durationSeconds === "number" &&
    Number.isFinite(track.durationSeconds) &&
    track.durationSeconds >= 0 &&
    (track.artists == null ||
      (Array.isArray(track.artists) &&
        track.artists.every(
          (artist) => typeof artist?.id === "string" && typeof artist.name === "string",
        )))
  );
}

export function checkedTracks(tracks: Track[]) {
  if (!Array.isArray(tracks) || !tracks.every(isPlaybackTrack))
    throw new Error("Invalid playback track list.");
  return tracks;
}
export function checkedCollection<T extends { tracks: Track[] }>(collection: T) {
  checkedTracks(collection?.tracks);
  return collection;
}
