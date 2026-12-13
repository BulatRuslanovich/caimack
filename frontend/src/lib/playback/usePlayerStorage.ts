// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { CROSSFADE_CHOICES } from "@/lib/playback/crossfade";
import type { PlaybackCollection, RadioSessionState, RepeatMode } from "@/lib/playback/playerTypes";
import { validRadioSession } from "@/lib/playback/radioSession";
import { readStoredJson, writeStored, writeStoredJson } from "@/lib/storage";
import type { Track } from "@/lib/types";
import { randomUuid } from "@/lib/randomUuid";
import { useEffect, useRef, useState } from "react";

const STORAGE_KEY = "music-streaming.player";

const POSITION_SAVE_INTERVAL_MS = 10_000;

export interface PersistedPlayer {
  queue: Track[];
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

export function readPersistedPlayer(userId: string | null): PersistedPlayer | null {
  // The old shared queue has no owner and cannot safely be assigned to a signed-in user.
  writeStored(STORAGE_KEY, null);
  if (!userId) return null;
  const stored = readStoredJson(`${STORAGE_KEY}:${userId}`);
  if (stored === null || typeof stored !== "object") return null;

  const saved = stored as Partial<PersistedPlayer> & Partial<Version>;
  const checkpoint = readStoredJson(positionKey(userId)) as (Version & { position: number }) | null;
  const position =
    saved.owner && checkpoint?.owner === saved.owner && checkpoint.revision === saved.revision
      ? checkpoint.position
      : saved.position;
  const queue = Array.isArray(saved.queue) ? saved.queue : [];
  const index = typeof saved.index === "number" ? saved.index : 0;
  const collection = saved.collection;

  return {
    queue,
    index: index >= 0 && index < queue.length ? index : -1,
    position: typeof position === "number" ? position : 0,
    volume: typeof saved.volume === "number" ? saved.volume : 1,
    muted: saved.muted === true,
    shuffle: saved.shuffle === true,
    repeat: saved.repeat === "all" || saved.repeat === "one" ? saved.repeat : "off",
    crossfade: (CROSSFADE_CHOICES as readonly unknown[]).includes(saved.crossfade)
      ? saved.crossfade!
      : 0,
    smartTransitions: saved.smartTransitions !== false,
    normalizeVolume: saved.normalizeVolume === true,
    autoplay: saved.autoplay !== false,
    radioSession: validRadioSession(saved.radioSession) ? saved.radioSession : null,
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

export function createSessionWriter(userId: string) {
  const key = `${STORAGE_KEY}:${userId}`;
  const owner = randomUuid();
  let revision = 0;

  const current = () => readStoredJson(key) as (PersistedPlayer & Partial<Version>) | null;
  const owns = (saved: Partial<Version> | null) =>
    saved?.owner === owner && saved.revision === revision;

  function save(
    snapshot: PersistedPlayer,
    mode: "claim" | "update",
    changed: PreferenceKey[] = [],
  ) {
    const commit = () => {
      const saved = current();
      if (mode === "update" && !owns(saved)) {
        // A paused, restored tab may adjust preferences without publishing its old queue.
        if (changed.length) {
          const preferences = Object.fromEntries(changed.map((key) => [key, snapshot[key]]));
          writeStoredJson(key, { ...saved, ...preferences });
        }
        return;
      }
      revision = (saved?.revision ?? 0) + 1;
      writeStoredJson(key, { ...snapshot, owner, revision });
    };

    // Serialize the ownership check and the write across same-origin tabs.
    if (navigator.locks) return navigator.locks.request(key, commit);
    commit();
  }

  function checkpoint(position: number) {
    // pagehide cannot wait for an asynchronous lock. A late position can never
    // replace a queue and is ignored on restore unless both versions match.
    if (revision && owns(current())) {
      writeStoredJson(positionKey(userId), { owner, revision, position });
    }
  }

  return { save, checkpoint };
}

export function usePersistedPlayer(
  userId: string | null,
  snapshot: PersistedPlayer,
  ready: boolean,
  activity: SessionActivity,
) {
  const [writer] = useState(() => (userId ? createSessionWriter(userId) : null));
  const latest = useRef(snapshot);
  const previous = useRef<{ snapshot: PersistedPlayer; activity: SessionActivity } | null>(null);
  const { isPlaying, localOutput } = activity;

  useEffect(() => {
    latest.current = snapshot;
    if (!ready || !writer) return;
    const last = previous.current;
    previous.current = { snapshot, activity };
    if (!localOutput || !last) return;

    const claim =
      activity.editRevision !== last.activity.editRevision ||
      (isPlaying && !last.activity.isPlaying);
    const before = last.snapshot;
    const changed = preferenceKeys.filter((key) => snapshot[key] !== before[key]);
    if (
      claim ||
      changed.length ||
      snapshot.queue !== before.queue ||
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
    const save = () => writer.checkpoint(latest.current.position);
    window.addEventListener("pagehide", save);
    const timer = isPlaying ? window.setInterval(save, POSITION_SAVE_INTERVAL_MS) : null;
    return () => {
      window.removeEventListener("pagehide", save);
      if (timer !== null) window.clearInterval(timer);
      save();
    };
  }, [ready, writer, localOutput, isPlaying]);
}
