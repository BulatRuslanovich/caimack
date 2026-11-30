// SPDX-License-Identifier: AGPL-3.0-only

import { recordEvent } from "@/lib/events";
import type { RadioMode, Track } from "@/lib/types";
import type { RadioSessionState } from "./playerTypes";

export interface RadioEntry {
  trackId: string;
  impressionId: string;
  sessionId?: string;
  mode: RadioMode;
  accepted?: boolean;
  attemptId?: string;
  listenedSeconds?: number;
  finished?: boolean;
}

type EntryTrack = Track & { radioEntry?: RadioEntry };

export function radioEntry(track: Track | null | undefined): RadioEntry | undefined {
  const entry = (track as EntryTrack | undefined)?.radioEntry;
  return entry?.trackId === track?.id ? entry : undefined;
}

export function withRadioEntry(track: Track, entry?: RadioEntry): Track {
  const copy: EntryTrack = { ...track };
  if (entry?.trackId === track.id) copy.radioEntry = { ...entry };
  else delete copy.radioEntry;
  return copy;
}

export function radioSourceFor(mode: RadioMode): string {
  return mode === "personal" ? "radio" : `radio:${mode}`;
}

export function acceptRadioEntries(tracks: Track[]) {
  for (const track of tracks) {
    const entry = radioEntry(track);
    if (!entry || entry.accepted) continue;
    entry.accepted = true;
    recordEvent({
      type: "radioQueueAccepted",
      trackId: track.id,
      impressionId: entry.impressionId,
      sessionId: entry.sessionId,
      source: radioSourceFor(entry.mode),
    });
  }
}

export function packRadioEntries(tracks: Track[], session: RadioSessionState | null | undefined) {
  const context = session ? { ...session } : null;
  if (context) delete context.entries;
  const entries: Record<string, RadioEntry> = {};
  tracks.forEach((track, index) => {
    const entry = radioEntry(track);
    if (entry) entries[index] = { ...entry };
  });
  if (Object.keys(entries).length === 0) return context;
  return { ...(context ?? { reasons: {}, mode: "autoplay" as const }), entries };
}

export function unpackRadioEntries(tracks: Track[], session: RadioSessionState | null | undefined) {
  return tracks.map((track, index) => {
    const entry = session?.entries?.[index];
    return entry || radioEntry(track) ? withRadioEntry(track, entry) : track;
  });
}
