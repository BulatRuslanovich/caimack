// SPDX-License-Identifier: AGPL-3.0-only

import { recordEvent } from "@/lib/events";
import { playSessionOf, sourceOf } from "@/lib/playback/playSource";
import { randomUuid } from "@/lib/randomUuid";
import type { Track } from "@/lib/types";
import { radioEntry, radioSourceFor, type RadioEntry } from "./radioEntries";

export interface ListeningTracker {
  begin(track: Track, defer?: boolean): void;
  activate(): void;
  accumulate(currentTime: number): void;
  reposition(currentTime: number): void;
  listenedSeconds(): number;
  checkpoint(): void;
  finish(type: "trackCompleted" | "trackSkipped" | "interrupted"): void;
  discard(): void;
}

interface Played {
  trackId: string;
  source?: string;
  sessionId?: string;
  seconds: number;
  position: number;
  duration: number;
  active?: boolean;
  entry?: RadioEntry;
  segmentId?: string;
  segmentSeconds: number;
}

const MAX_LISTENING_STEP_SECONDS = 2;

const HEARTBEAT_INTERVAL_SECONDS = 30;

const IDLE: Played = { trackId: "", seconds: 0, position: 0, duration: 0, segmentSeconds: 0 };

const HISTORY_THRESHOLD_SECONDS = 30;

export function historyThresholdFor(durationSeconds: number): number {
  return Math.min(HISTORY_THRESHOLD_SECONDS, Math.max(durationSeconds - 1, 1));
}

export function createListeningTracker(record = recordEvent): ListeningTracker {
  let played: Played = { ...IDLE };
  let heartbeatAt = 0;
  const heard = new Set<string>();

  const progressEvent = (
    type: "trackPlayed" | "trackCompleted" | "trackSkipped",
    endReason?: "completed" | "skip" | "interrupted",
  ) =>
    record({
      type,
      trackId: played.trackId,
      positionSeconds: Math.floor(played.position),
      listenedSeconds: Math.floor(played.seconds),
      durationSeconds: played.duration,
      source: played.source,
      sessionId: played.sessionId,
      ...(played.entry && {
        impressionId: played.entry.impressionId,
        attemptId: played.entry.attemptId,
        segmentId: played.segmentId,
        segmentListenedMs: Math.floor(played.segmentSeconds * 1000),
      }),
      ...(endReason && { endReason }),
    });

  function activate() {
    if (!played.trackId || played.active) return;
    played.active = true;
    const entry = played.entry;
    if (entry) {
      entry.attemptId ??= randomUuid();
      played.segmentId = randomUuid();
    }
    record({
      type: "trackStarted",
      trackId: played.trackId,
      durationSeconds: played.duration,
      source: played.source,
      sessionId: played.sessionId,
      ...(entry && {
        impressionId: entry.impressionId,
        attemptId: entry.attemptId,
        eventId: entry.attemptId,
      }),
    });
    if (heard.has(played.trackId) && !played.source?.startsWith("radio")) {
      record({
        type: "trackReplayed",
        trackId: played.trackId,
        durationSeconds: played.duration,
        source: played.source,
      });
    }
    heard.add(played.trackId);
  }

  return {
    activate,
    discard() {
      heard.delete(played.trackId);
      played = { ...IDLE };
    },
    listenedSeconds: () => Math.floor(played.seconds),
    checkpoint() {
      if (played.active && played.seconds > 0) progressEvent("trackPlayed");
    },
    reposition(currentTime) {
      played.position = currentTime;
    },
    begin(track, defer = false) {
      const metadata = radioEntry(track);
      const entry = metadata?.finished ? undefined : metadata;
      const source = metadata ? radioSourceFor(metadata.mode) : sourceOf(track.id);
      const sessionId = metadata?.sessionId ?? playSessionOf(track.id);
      played = {
        trackId: track.id,
        source,
        sessionId,
        seconds: entry?.listenedSeconds ?? 0,
        segmentSeconds: 0,
        position: 0,
        duration: track.durationSeconds,
        entry,
      };
      heartbeatAt = played.seconds;
      if (!defer) activate();
    },

    accumulate(currentTime) {
      if (!played.trackId) return;
      activate();

      const delta = currentTime - played.position;
      if (delta > 0 && delta < MAX_LISTENING_STEP_SECONDS) {
        played.seconds += delta;
        played.segmentSeconds += delta;
      }
      if (played.entry) played.entry.listenedSeconds = played.seconds;

      played.position = currentTime;

      if (played.seconds - heartbeatAt >= HEARTBEAT_INTERVAL_SECONDS) {
        heartbeatAt = played.seconds;
        progressEvent("trackPlayed");
      }
    },

    finish(type) {
      if (played.active) {
        if (played.entry) played.entry.finished = true;
        if (type === "interrupted") progressEvent("trackPlayed", "interrupted");
        else progressEvent(type, type === "trackCompleted" ? "completed" : "skip");
      }
      played = { ...IDLE };
    },
  };
}
