// SPDX-License-Identifier: AGPL-3.0-only

import type { Track } from "@/lib/types";
import { queueEntryKey, restoreQueueEntry } from "./queueEntries";
import { radioEntry, type RadioEntry } from "./radioEntries";

// Bound each structured clone. IndexedDB completes each request in a separate task.
export const CHUNK_SIZE = 512;

type Artist = Pick<Track, "artistId" | "artistName">;
type Album = Pick<Track, "albumId" | "albumTitle">;

export interface QueueChunk {
  artists: Artist[];
  albums: Album[];
  tracks: (Omit<Track, keyof Artist | keyof Album> & { artist: number; album: number })[];
  entries: { key: string; track: number; radio?: RadioEntry; originalRank?: number }[];
}

export function packChunk(
  queue: Track[],
  start: number,
  originalRanks?: ReadonlyMap<string, number>,
): QueueChunk {
  const chunk: QueueChunk = { artists: [], albums: [], tracks: [], entries: [] };
  const tracks = new Map<string, number>();
  const artists = new Map<string, number>();
  const albums = new Map<string, number>();
  for (let i = start; i < Math.min(queue.length, start + CHUNK_SIZE); i++) {
    const item = queue[i];
    let track = tracks.get(item.id);
    if (track === undefined) {
      const { artistId, artistName, albumId, albumTitle, ...metadata } = item as Track & {
        radioEntry?: RadioEntry;
      };
      delete metadata.radioEntry;
      let artist = artists.get(artistId);
      if (artist === undefined) {
        artist = chunk.artists.push({ artistId, artistName }) - 1;
        artists.set(artistId, artist);
      }
      const albumKey = albumId ?? albumTitle ?? "";
      let album = albums.get(albumKey);
      if (album === undefined) {
        album = chunk.albums.push({ albumId, albumTitle }) - 1;
        albums.set(albumKey, album);
      }
      track = chunk.tracks.push({ ...metadata, artist, album }) - 1;
      tracks.set(item.id, track);
    }
    const key = queueEntryKey(item);
    chunk.entries.push({
      key,
      track,
      radio: radioEntry(item),
      ...(originalRanks && { originalRank: originalRanks.get(key) ?? -1 }),
    });
  }
  return chunk;
}

export function unpackChunk(
  chunk: QueueChunk,
  queue: Track[],
  originalRanks?: Map<string, number>,
) {
  for (const entry of chunk.entries) {
    if (!entry || typeof entry.key !== "string" || !entry.key || !Number.isInteger(entry.track))
      throw new Error("Invalid queue entry");
    const { artist, album, ...metadata } = chunk.tracks[entry.track];
    if (!chunk.artists[artist] || !chunk.albums[album]) throw new Error("Invalid queue metadata");
    const track = {
      ...metadata,
      ...chunk.artists[artist],
      ...chunk.albums[album],
      ...(entry.radio && { radioEntry: entry.radio }),
    };
    // Missing ranks predate shuffle persistence. -1 denotes a later insertion.
    if (originalRanks && entry.originalRank !== -1)
      originalRanks.set(entry.key, entry.originalRank ?? queue.length);
    queue.push(restoreQueueEntry(track, entry.key));
  }
}
