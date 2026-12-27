// SPDX-License-Identifier: AGPL-3.0-only

import type { Track } from "@/lib/types";
import type { RadioSessionState } from "./playerTypes";

/** A collection remains active after shuffling or reordering its occurrences. */
export function matchesCollection(
  collection: Track[],
  queue: Track[],
  current: string | null,
  radio: RadioSessionState | null,
): boolean {
  if (
    current === null ||
    collection.length > queue.length ||
    !collection.some(({ id }) => id === current)
  )
    return false;

  const counts = new Map<string, number>();
  for (const { id } of collection) counts.set(id, (counts.get(id) ?? 0) + 1);
  let remaining = collection.length;
  for (const { id } of queue) {
    const count = counts.get(id);
    // Ignore autoplay additions, but count manual picks and repeated collection tracks.
    if (
      count === undefined &&
      radio?.reasons &&
      Object.hasOwn(radio.reasons, id) &&
      !radio.manualTrackIds?.includes(id)
    )
      continue;
    if (!count) return false;
    counts.set(id, count - 1);
    remaining--;
  }
  return remaining === 0;
}
