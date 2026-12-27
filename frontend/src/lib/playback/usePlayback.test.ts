// SPDX-License-Identifier: AGPL-3.0-only

import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { Track } from "@/lib/types";
import { useCollectionPlayback } from "./usePlayback";

const player = vi.hoisted(() => ({
  queue: [] as Track[],
  currentTrack: null as Track | null,
  isPlaying: true,
  radioSession: null as { reasons: Record<string, unknown>; manualTrackIds?: string[] } | null,
  toggle: vi.fn(),
  playQueue: vi.fn(),
  playTrack: vi.fn(),
}));

vi.mock("@/contexts/PlayerContext", () => ({
  useNowPlaying: () => ({
    currentTrackId: player.currentTrack?.id ?? null,
    isPlaying: player.isPlaying,
  }),
  useQueueView: () => player,
  usePlayerActions: () => player,
}));

const tracks = (...ids: string[]) => ids.map((id) => ({ id }) as Track);

function playback() {
  let value!: ReturnType<typeof useCollectionPlayback>;
  function Probe() {
    value = useCollectionPlayback();
    return null;
  }
  renderToStaticMarkup(createElement(Probe));
  return value;
}

describe("playing a collection", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    player.queue = tracks("a", "shared");
    player.currentTrack = player.queue[1];
    player.isPlaying = true;
    player.radioSession = null;
  });

  it("replaces another collection even when it contains the current track", () => {
    const next = tracks("b", "shared");
    const view = playback();
    expect(view.isCurrentCollection(next)).toBe(false);
    view.playSet(next, 1);
    expect(player.playQueue).toHaveBeenCalledWith(next, 1);
    expect(player.toggle).not.toHaveBeenCalled();
  });

  it("toggles the same ordered queue even after advancing beyond its first track", () => {
    const same = tracks("a", "shared");
    const view = playback();
    expect(view.isCurrentCollection(same)).toBe(true);
    view.playSet(same);
    expect(player.toggle).toHaveBeenCalledOnce();
    expect(player.playQueue).not.toHaveBeenCalled();
  });

  it("toggles the same collection after shuffle, reordering or starting in the middle", () => {
    const same = tracks("shared", "a");
    const view = playback();
    expect(view.isCurrentCollection(same)).toBe(true);
    view.playSet(same);
    expect(player.toggle).toHaveBeenCalledOnce();
    expect(player.playQueue).not.toHaveBeenCalled();
  });

  it("resumes a paused collection without replacing its shuffled queue", () => {
    player.isPlaying = false;
    const same = tracks("shared", "a");
    const view = playback();
    expect(view.isPlaying).toBe(false);
    expect(view.isCurrentCollection(same)).toBe(true);
    view.playSet(same);
    expect(player.toggle).toHaveBeenCalledOnce();
    expect(player.playQueue).not.toHaveBeenCalled();
  });

  it.each([
    ["a", "shared", "shared"],
    ["a", "a"],
  ])("replaces a queue with different repeated entries: %j", (...ids) => {
    const next = tracks(...ids);
    playback().playSet(next);
    expect(player.playQueue).toHaveBeenCalledWith(next, 0);
    expect(player.toggle).not.toHaveBeenCalled();
  });

  it("does nothing for an empty collection", () => {
    playback().playSet([]);
    expect(player.playQueue).not.toHaveBeenCalled();
    expect(player.toggle).not.toHaveBeenCalled();
  });

  it("still toggles the collection while automatic recommendations wait at the end", () => {
    const collection = tracks("a", "shared");
    player.queue = tracks("shared", "a", "radio");
    player.radioSession = { reasons: { radio: {} } };
    const view = playback();
    expect(view.isCurrentCollection(collection)).toBe(true);
    view.playSet(collection);
    expect(player.toggle).toHaveBeenCalledOnce();
    expect(player.playQueue).not.toHaveBeenCalled();
  });

  it("counts a manually pinned recommendation as part of the queue", () => {
    player.queue = tracks("a", "shared", "radio");
    player.radioSession = { reasons: { radio: {} }, manualTrackIds: ["radio"] };
    expect(playback().isCurrentCollection(tracks("a", "shared"))).toBe(false);
  });

  it("starts playback when there is no current track", () => {
    player.currentTrack = null;
    playback().playSet(player.queue);
    expect(player.playQueue).toHaveBeenCalledWith(player.queue, 0);
  });
});
