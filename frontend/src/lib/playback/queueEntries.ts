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
  const available = new Map<string, string[]>();
  for (const track of previous) {
    const keys = available.get(track.id) ?? [];
    keys.push(queueEntryKey(track));
    available.set(track.id, keys);
  }
  const used = new Set<string>();
  let changed = false;
  const entries = tracks.map((track) => {
    const own = (track as Entry)[ENTRY];
    const key =
      own && !used.has(own)
        ? own
        : (available.get(track.id)?.find((key) => !used.has(key) && !reserved.has(key)) ??
          `entry-${++sequence}`);
    used.add(key);
    if (own === key) return track;
    changed = true;
    return { ...track, [ENTRY]: key };
  });
  return changed ? entries : tracks;
}
