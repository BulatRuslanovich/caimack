// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it, vi } from "vitest";
import { positionAt, remoteActions, remoteState } from "./connect";
import type { ConnectPlayback } from "./connect";
import type { Track } from "@/lib/types";
import { RemoteQueue, remoteView, handoff } from "./connectQueue";
import { api } from "@/lib/api";

const tracks = ["first", "second", "third"].map(
  (id) => ({ id, title: id, durationSeconds: 120 }) as Track,
);
const active: ConnectPlayback = {
  deviceId: "computer",
  queueRevision: 12,
  reportedAt: new Date(0).toISOString(),
  trackIds: tracks.map((track) => track.id),
  index: 0,
  order: [0, 2, 1],
  positionSeconds: 15,
  isPlaying: true,
  buffering: false,
  volume: 0.6,
  muted: false,
  shuffle: true,
  repeat: "off",
  radio: null,
  crossfade: 0,
  smartTransitions: true,
  normalizeVolume: false,
  autoplay: true,
  sleepTimer: null,
};

describe("the existing player controlling a remote renderer", () => {
  it("uses the renderer's shuffle order and modes, including the next track", () => {
    const state = remoteState(active, tracks);
    expect(state.nextTrack?.id).toBe("third");
    expect(state.volume).toBe(0.6);
    expect(state.shuffle).toBe(true);
  });

  it("advances progress only while online, playing and not buffering, and clamps it to duration", () => {
    expect(positionAt(active, 1000, 4000, 120, true)).toBe(18);
    expect(positionAt(active, 1000, 4000, 120, false)).toBe(15);
    expect(positionAt({ ...active, buffering: true }, 1000, 4000, 120, true)).toBe(15);
    expect(positionAt(active, 1000, 400000, 120, true)).toBe(120);
  });

  it("routes transport, seek and volume to the renderer through the same player actions", () => {
    const send = vi.fn().mockResolvedValue(undefined);
    const state = remoteState(active, tracks);
    const actions = remoteActions(
      state,
      { position: 15, duration: 120, buffered: 0, getPosition: () => 18 },
      12,
      send,
      vi.fn(),
      vi.fn(),
    );
    actions.toggle();
    actions.next();
    actions.previous();
    actions.seekBy(10);
    actions.setVolume(0.3);
    expect(send.mock.calls.map((call) => call[0])).toEqual([
      { type: "setPlaying", playing: false },
      { type: "next" },
      { type: "previous" },
      { type: "seek", positionSeconds: 28 },
      { type: "setVolume", volume: 0.3 },
    ]);
  });

  it("fences edits with queue revision and track identity, even for duplicate titles", () => {
    const send = vi.fn().mockResolvedValue(undefined);
    const actions = remoteActions(
      remoteState(active, tracks),
      { position: 15, duration: 120, buffered: 0, getPosition: () => 15 },
      12,
      send,
      vi.fn(),
      vi.fn(),
    );
    actions.removeFromQueue(1);
    actions.moveInQueue(2, 1);
    actions.jumpTo(2);
    expect(send.mock.calls).toEqual([
      [{ type: "remove", index: 1, trackId: "second" }, 12],
      [{ type: "move", from: 2, to: 1, trackId: "third" }, 12],
      [{ type: "jump", index: 2, trackId: "third" }, 12],
    ]);
  });

  it("starts a library track on the selected device and preserves its context queue", () => {
    const send = vi.fn().mockResolvedValue(undefined);
    const actions = remoteActions(
      remoteState(active, tracks),
      { position: 15, duration: 120, buffered: 0, getPosition: () => 15 },
      12,
      send,
      vi.fn(),
      vi.fn(),
    );
    actions.playTrack(tracks[2], tracks);
    expect(send.mock.calls[0][0]).toMatchObject({
      type: "play",
      trackIds: ["first", "second", "third"],
      index: 2,
      playing: true,
    });
  });

  it("keeps radio and actual playback order when restoring a remote queue", () => {
    const send = vi.fn().mockResolvedValue(undefined);
    const radio = {
      mode: "playlist" as const,
      seedTrackId: "first",
      playlistId: "playlist",
      sessionId: "radio-session",
      reasons: {},
    };
    const actions = remoteActions(
      remoteState({ ...active, radio }, tracks),
      { position: 15, duration: 120, buffered: 0, getPosition: () => 15 },
      12,
      send,
      vi.fn(),
      vi.fn(),
    );
    actions.restoreQueue(actions.snapshotQueue());
    expect(send.mock.calls[0][0]).toMatchObject({ type: "play", order: [0, 2, 1], radio });
  });

  it("discards playlist radio prepared for an outdated device selection", async () => {
    const batch = Promise.withResolvers<Awaited<ReturnType<typeof api.radio>>>();
    const request = vi.spyOn(api, "radio").mockReturnValueOnce(batch.promise);
    const send = vi.fn();
    let isCurrent = true;
    const actions = remoteActions(
      remoteState(active, tracks),
      { position: 15, duration: 120, buffered: 0, getPosition: () => 15 },
      12,
      send,
      vi.fn(),
      vi.fn(),
      () => () => isCurrent,
    );
    try {
      const start = actions.startPlaylistRadio("playlist", tracks);
      isCurrent = false;
      batch.resolve({
        playlistSeedCount: 2,
        tracks: [{ track: tracks[0], reason: { kind: "soundsLikePlaylist" } }],
      });
      expect(await start).toBe("unavailable");
      expect(send).not.toHaveBeenCalled();
    } finally {
      request.mockRestore();
    }
  });
});

it("keeps the player and queue references stable for clock updates", () => {
  const view = remoteView(null, active, tracks, 1);
  const update = remoteView(
    view,
    { ...active, positionSeconds: 21, reportedAt: "later" },
    view.state.queue,
    2,
  );
  expect(update.state).toBe(view.state);
  expect(update.receivedAt).toBe(2);
  expect(handoff(update.active)).toMatchObject({
    positionSeconds: 21,
    order: [0, 2, 1],
    playing: true,
  });
});

it("uses the newest progress during a slow lookup and discards results from a replaced queue", async () => {
  const first = Promise.withResolvers<Track[]>();
  const second = Promise.withResolvers<Track[]>();
  const lookup = vi
    .spyOn(api, "lookupTracks")
    .mockReturnValueOnce(first.promise)
    .mockReturnValueOnce(second.promise);
  const commit = vi.fn();
  const queue = new RemoteQueue();
  try {
    queue.load("server", active, [], null, commit);
    queue.load("server", { ...active, positionSeconds: 20 }, [], null, commit);
    expect(lookup).toHaveBeenCalledTimes(1);
    first.resolve(tracks);
    await vi.waitFor(() =>
      expect(commit).toHaveBeenCalledWith(expect.objectContaining({ positionSeconds: 20 }), tracks),
    );
    queue.load("server", { ...active, queueRevision: 33 }, [], null, commit);
    queue.cancel();
    expect(lookup.mock.calls[1][1]?.aborted).toBe(true);
    second.resolve(tracks);
    await second.promise;
    expect(commit).toHaveBeenCalledTimes(1);
  } finally {
    lookup.mockRestore();
  }
});
