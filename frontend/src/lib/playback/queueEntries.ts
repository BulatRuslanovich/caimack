// SPDX-License-Identifier: AGPL-3.0-only

import type { Track } from "@/lib/types";

const ENTRY = Symbol("queue-entry");
type Entry = Track & { [ENTRY]?: string };
let sequence = 0;

export function restoreQueueEntry(track: Track, key: string): Track {
  const number = /^entry-(\d+)$/.exec(key);
  if (number) sequence = Math.max(sequence, Number(number[1]));
  return { ...track, [ENTRY]: key } as Entry;
}

export function queueEntryKey(track: Track): string {
  return (track as Entry)[ENTRY] ?? track.id;
}

export function sameQueueEntryOrder(left: Track[], right: Track[]): boolean {
  return (
    left.length === right.length &&
    left.every((track, index) => queueEntryKey(track) === queueEntryKey(right[index]))
  );
}

export function queueEntries(tracks: Track[], previous: Track[] = []): Track[] {
  const reserved = new Set<string>();
  for (const track of tracks) {
    const key = (track as Entry)[ENTRY];
    if (key) reserved.add(key);
  }
  if (reserved.size === tracks.length) return tracks;
  // Pop in original order so even a queue of one repeated song takes a single pass.
  const available = new Map<string, string[]>();
  for (let i = previous.length - 1; i >= 0; i--) {
    const track = previous[i];
    const key = queueEntryKey(track);
    if (reserved.has(key)) continue;
    const keys = available.get(track.id);
    if (keys) keys.push(key);
    else available.set(track.id, [key]);
  }
  const used = new Set<string>();
  return tracks.map((track) => {
    const own = (track as Entry)[ENTRY];
    if (own && !used.has(own)) {
      used.add(own);
      return track;
    }
    const keys = available.get(track.id);
    let key = keys?.pop();
    while (key && used.has(key)) key = keys?.pop();
    key ??= `entry-${++sequence}`;
    used.add(key);
    return { ...track, [ENTRY]: key };
  });
}
