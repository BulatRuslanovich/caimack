// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { CROSSFADE_CHOICES } from "@/lib/playback/crossfade";
import type { PlaybackCollection, RadioSessionState, RepeatMode } from "@/lib/playback/playerTypes";
import { validRadioSession } from "@/lib/playback/radioSession";
import { readStored, readStoredJson, writeStored } from "@/lib/storage";
import type { Track } from "@/lib/types";
import { randomUuid } from "@/lib/randomUuid";
import { useEffect, useRef } from "react";
import { loadSession, replaceQueue, updateSession, type Cursor } from "./playerDatabase";
import { isPlaybackTrack } from "./playbackTracks";
import { queueRanks } from "./playerQueue";
import { queueEntries } from "./queueEntries";
import { radioEntry, type RadioEntry } from "./radioEntries";

const STORAGE_KEY = "music-streaming.player";

const POSITION_SAVE_INTERVAL_MS = 10_000;

export interface PersistedPlayer {
  queue: Track[];
  originalRanks?: ReadonlyMap<string, number>;
  index: number;
  position: number;
  volume: number;
  muted: boolean;
  shuffle: boolean;
  repeat: RepeatMode;
  crossfade: number;
  smartTransitions: boolean;
  normalizeVolume: boolean;
  autoplay: boolean;
  radioSession?: RadioSessionState | null;
  collection?: PlaybackCollection | null;
}

function readLegacy(userId: string): PersistedPlayer | null {
  // The old shared queue has no owner and cannot safely be assigned to a signed-in user.
  writeStored(STORAGE_KEY, null);

  const stored = readStoredJson(`${STORAGE_KEY}:${userId}`);
  if (stored === null || typeof stored !== "object") return null;

  const saved = stored as Partial<PersistedPlayer> & Partial<Version>;
  const checkpoint = readStoredJson(positionKey(userId)) as (Version & { position: number }) | null;
  const position =
    saved.owner && checkpoint?.owner === saved.owner && checkpoint.revision === saved.revision
      ? checkpoint.position
      : saved.position;
  return normalizeSnapshot({ ...saved, position }, true);
}

function normalizeSnapshot(saved: Partial<PersistedPlayer>, legacy = false): PersistedPlayer {
  const { collection, position } = saved;
  const index = legacy && saved.index === undefined ? 0 : saved.index;
  const valid =
    Array.isArray(saved.queue) &&
    typeof index === "number" &&
    Number.isInteger(index) &&
    index >= 0 &&
    index < saved.queue.length &&
    saved.queue.every(isPlaybackTrack);
  const queue = valid ? (legacy ? queueEntries(saved.queue!) : saved.queue!) : [];

  return {
    queue,
    // Legacy snapshots only know the visible order.
    originalRanks:
      valid && saved.shuffle === true
        ? legacy
          ? queueRanks(queue)
          : saved.originalRanks
        : undefined,
    index: valid ? index : -1,
    position:
      valid && typeof position === "number" && Number.isFinite(position) && position >= 0
        ? position
        : 0,
    volume:
      typeof saved.volume === "number" && saved.volume >= 0 && saved.volume <= 1 ? saved.volume : 1,
    muted: saved.muted === true,
    shuffle: saved.shuffle === true,
    repeat: saved.repeat === "all" || saved.repeat === "one" ? saved.repeat : "off",
    crossfade: (CROSSFADE_CHOICES as readonly unknown[]).includes(saved.crossfade)
      ? saved.crossfade!
      : 0,
    smartTransitions: saved.smartTransitions !== false,
    normalizeVolume: saved.normalizeVolume === true,
    autoplay: saved.autoplay !== false,
    radioSession: valid && validRadioSession(saved.radioSession) ? saved.radioSession : null,
    ...(queue.length > 0 &&
      collection &&
      (collection.kind === "album" || collection.kind === "playlist") &&
      typeof collection.id === "string" && { collection }),
  };
}

interface Version {
  owner: string;
  revision: number;
}

const positionKey = (userId: string) => `${STORAGE_KEY}:${userId}:position`;

export interface SessionActivity {
  isPlaying: boolean;
  localOutput: boolean;
  editRevision: number;
}

const preferenceKeys = [
  "volume",
  "muted",
  "repeat",
  "crossfade",
  "smartTransitions",
  "normalizeVolume",
  "autoplay",
] as const;
type PreferenceKey = (typeof preferenceKeys)[number];

interface Checkpoint extends Version {
  position: number;
  radio?: RadioEntry;
}

export function createSessionWriter(userId: string, onFailure: () => void = () => {}) {
  const key = `${STORAGE_KEY}:${userId}`;
  const owner = randomUuid();
  let committed: { cursor: Cursor; snapshot: PersistedPlayer } | undefined;
  let warned = false;
  function failed() {
    if (!warned) onFailure();
    warned = true;
  }

  function publish(cursor: Cursor, snapshot: PersistedPlayer) {
    committed = { cursor, snapshot };
    writeStored(key, null);
    writePosition(cursor, snapshot.position);
  }

  function writePosition(cursor: Cursor, position: number) {
    const track = committed?.snapshot.queue[cursor.index];
    const value: Checkpoint = {
      owner,
      revision: cursor.revision,
      position,
      radio: radioEntry(track),
    };
    try {
      window.localStorage.setItem(positionKey(userId), JSON.stringify(value));
    } catch {
      failed();
    }
  }

  async function save(
    snapshot: PersistedPlayer,
    mode: "claim" | "update" | "migrate",
    changed: PreferenceKey[] = [],
  ) {
    try {
      const cursor = await updateSession(userId, async (tx, previous) => {
        if (mode === "migrate" && previous) return;
        const sessions = tx.objectStore("sessions");
        const { queue, originalRanks, radioSession, ...settings } = snapshot;
        const owns = previous?.owner === owner && previous.revision === committed?.cursor.revision;
        if (mode === "update" && !owns) {
          if (changed.length) {
            // A settings-only record would hide the last good snapshot after a failed migration.
            if (!previous && readStored(key) !== null) return;
            const preferences = Object.fromEntries(changed.map((key) => [key, snapshot[key]]));
            const initial = previous ?? {
              ...settings,
              index: -1,
              position: 0,
              collection: null,
              owner: "",
              revision: 0,
              queueRevision: 0,
              length: 0,
            };
            await sessions.put({ ...initial, ...preferences }, userId);
          }
          return;
        }
        const revision = (previous?.revision ?? 0) + 1;
        const sameQueue =
          previous &&
          committed?.cursor.queueRevision === previous.queueRevision &&
          committed.snapshot.queue === queue &&
          committed.snapshot.originalRanks === originalRanks;
        if (!sameQueue) {
          await replaceQueue(tx, userId, queue, originalRanks);
        } else if (committed && committed.cursor.index !== snapshot.index) {
          // The tracker mutates the outgoing radio attempt in place.
          const index = committed.cursor.index;
          const entry = radioEntry(queue[index]);
          if (entry) await tx.objectStore("progress").put(entry, [userId, index]);
        }
        if (!sameQueue || committed?.snapshot.radioSession !== radioSession)
          await tx.objectStore("radio").put(radioSession ?? null, userId);
        const next: Cursor = {
          ...settings,
          owner,
          revision,
          length: queue.length,
          queueRevision: sameQueue ? previous.queueRevision : revision,
        };
        await sessions.put(next, userId);
        return next;
      });
      if (cursor) publish(cursor, snapshot);
    } catch {
      failed();
    }
  }

  async function restore(): Promise<PersistedPlayer | null> {
    try {
      const saved = await loadSession(userId);
      if (saved) {
        const { queue, originalRanks, radioSession, ...cursor } = saved;
        const mark = readStoredJson(positionKey(userId)) as Checkpoint | null;
        if (mark?.owner === cursor.owner && mark.revision === cursor.revision) {
          if (Number.isFinite(mark.position) && mark.position >= 0) cursor.position = mark.position;
          const entry = radioEntry(queue[cursor.index]);
          if (entry && mark.radio?.impressionId === entry.impressionId)
            Object.assign(entry, mark.radio);
        }
        const snapshot = normalizeSnapshot({ ...cursor, queue, originalRanks, radioSession });
        committed = { cursor, snapshot };
        return snapshot;
      }
    } catch {
      failed();
      return readLegacy(userId);
    }
    const legacy = readLegacy(userId);
    if (legacy) await save(legacy, "migrate");
    return legacy;
  }

  function checkpoint(position: number, snapshot?: PersistedPlayer) {
    if (!committed || committed.cursor.owner !== owner) return;
    if (
      snapshot &&
      (snapshot.queue !== committed.snapshot.queue || snapshot.index !== committed.cursor.index)
    )
      return;
    const mark = readStoredJson(positionKey(userId)) as Checkpoint | null;
    if (mark?.owner === owner && mark.revision === committed.cursor.revision)
      writePosition(committed.cursor, position);
  }

  return { save, checkpoint, restore };
}

export function usePersistedPlayer(
  writer: ReturnType<typeof createSessionWriter> | null,
  snapshot: PersistedPlayer,
  ready: boolean,
  activity: SessionActivity,
) {
  const latest = useRef(snapshot);
  const previous = useRef<{ snapshot: PersistedPlayer; activity: SessionActivity } | null>(null);
  const { isPlaying, localOutput } = activity;

  useEffect(() => {
    latest.current = snapshot;
    if (!ready || !writer) return;
    const last = previous.current;
    previous.current = { snapshot, activity };
    if (!localOutput) return;
    if (!last) {
      if (activity.editRevision || isPlaying) void writer.save(snapshot, "claim");
      return;
    }

    const claim =
      activity.editRevision !== last.activity.editRevision ||
      (isPlaying && !last.activity.isPlaying);
    const before = last.snapshot;
    const changed = preferenceKeys.filter((key) => snapshot[key] !== before[key]);
    if (
      claim ||
      changed.length ||
      snapshot.queue !== before.queue ||
      snapshot.originalRanks !== before.originalRanks ||
      snapshot.index !== before.index ||
      snapshot.shuffle !== before.shuffle ||
      snapshot.radioSession !== before.radioSession ||
      snapshot.collection !== before.collection
    ) {
      void writer.save(snapshot, claim ? "claim" : "update", changed);
    }
  });

  useEffect(() => {
    if (!ready || !writer || !localOutput) return;
    const save = () => writer.checkpoint(latest.current.position, latest.current);
    window.addEventListener("pagehide", save);
    const timer = isPlaying ? window.setInterval(save, POSITION_SAVE_INTERVAL_MS) : null;
    return () => {
      window.removeEventListener("pagehide", save);
      if (timer !== null) window.clearInterval(timer);
      save();
    };
  }, [ready, writer, localOutput, isPlaying]);
}
