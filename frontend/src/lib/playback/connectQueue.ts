// SPDX-License-Identifier: AGPL-3.0-only

import { replaceEqualDeep } from "@tanstack/react-query";
import type { Track } from "@/lib/types";
import { positionAt, remoteState, type ConnectCommand, type ConnectPlayback } from "./connect";
import type { PlayerState } from "./playerTypes";
import { lookupQueue } from "./connectCommands";
import { sameQueue } from "./connectReports";
import { queueEntries } from "./queueEntries";
import { packRadioEntries, unpackRadioEntries } from "./radioEntries";

export function playbackState(
  state: PlayerState,
  positionSeconds: number,
): Omit<ConnectPlayback, "deviceId" | "queueRevision" | "reportedAt"> {
  return {
    trackIds: state.queue.map((track) => track.id),
    index: Math.max(0, state.currentIndex),
    order: state.queueOrder,
    positionSeconds,
    isPlaying: state.isPlaying,
    buffering: state.buffering,
    volume: state.volume,
    muted: state.muted,
    shuffle: state.shuffle,
    repeat: state.repeat,
    radio: packRadioEntries(state.queue, state.radioSession),
    collection: state.collection,
    crossfade: state.crossfade,
    smartTransitions: state.smartTransitions,
    normalizeVolume: state.normalizeVolume,
    autoplay: state.autoplay,
    sleepTimer: state.sleepTimer,
  };
}

export function handoff(
  active: ReturnType<typeof playbackState>,
  positionSeconds = active.positionSeconds,
  playing = active.isPlaying,
): Extract<ConnectCommand, { type: "play" }> {
  const { trackIds, index, shuffle, repeat, order, radio, collection } = active;
  return {
    type: "play",
    trackIds,
    index,
    positionSeconds,
    playing,
    shuffle,
    repeat,
    order,
    radio,
    collection,
  };
}

export interface RemoteView {
  active: ConnectPlayback;
  state: PlayerState;
  receivedAt: number;
}

export function remotePosition(view: RemoteView, now: number, online: boolean) {
  return positionAt(
    view.active,
    view.receivedAt,
    now,
    view.state.currentTrack?.durationSeconds ?? 0,
    online,
  );
}

/** Progress updates must keep the queue and per-occurrence keys stable. */
export function remoteView(
  previous: RemoteView | null,
  next: ConnectPlayback,
  tracks: Track[],
  now: number,
): RemoteView {
  const active = replaceEqualDeep(previous?.active, next);
  const sameDevice = previous?.active.deviceId === active.deviceId;
  const before = previous?.state.queue;
  const queue =
    before === tracks && previous?.active.radio === active.radio
      ? tracks
      : queueEntries(replaceEqualDeep(before, unpackRadioEntries(tracks, active.radio)), before);
  const state = remoteState(active, queue);
  return {
    active,
    state: previous && queue === before ? replaceEqualDeep(previous.state, state) : state,
    receivedAt:
      sameDevice && previous?.active.reportedAt === active.reportedAt ? previous.receivedAt : now,
  };
}

/** A slow catalog request can span several progress reports for the same queue. */
export class RemoteQueue {
  private pending?: { epoch: string; active: ConnectPlayback; request: AbortController };
  cancel() {
    this.pending?.request.abort();
    this.pending = undefined;
  }

  load(
    epoch: string,
    active: ConnectPlayback,
    local: Track[],
    previous: RemoteView | null,
    commit: (active: ConnectPlayback, tracks: Track[]) => void,
  ) {
    const pending = this.pending;
    if (
      pending &&
      pending.epoch === epoch &&
      pending.active.deviceId === active.deviceId &&
      pending.active.queueRevision === active.queueRevision
    ) {
      pending.active = active;
      return;
    }
    this.cancel();
    if (previous && sameQueue(previous.active, active.deviceId, active)) {
      commit(active, previous.state.queue);
      return;
    }
    const known = new Map(
      [...local, ...(previous?.state.queue ?? [])].map((track) => [track.id, track]),
    );
    const missing = [...new Set(active.trackIds)].filter((id) => !known.has(id));
    const resolve = () => active.trackIds.map((id) => known.get(id)!);
    if (!missing.length) {
      commit(active, resolve());
      return;
    }
    const loading = { epoch, active, request: new AbortController() };
    this.pending = loading;
    void lookupQueue(missing, loading.request.signal)
      .then((tracks) => {
        if (this.pending !== loading) return;
        for (const track of tracks) known.set(track.id, track);
        commit(loading.active, resolve());
      })
      .catch(() => {
        /* The next snapshot retries unavailable tracks. */
      })
      .finally(() => {
        if (this.pending === loading) this.pending = undefined;
      });
  }
}
