// SPDX-License-Identifier: AGPL-3.0-only

import { beforeEach, describe, expect, it, vi } from "vitest";
import type { PlaybackEventInput } from "@/lib/events";
import {
  createListeningTracker,
  historyThresholdFor,
  type ListeningTracker,
} from "@/lib/playback/playbackTelemetry";
import { tagSource } from "@/lib/playback/playSource";
import type { Track } from "@/lib/types";

const song: Track = {
  id: "song",
  title: "Song",
  artistId: "artist",
  artistName: "Artist",
  durationSeconds: 210,
  originalFileName: "song.mp3",
  isFavorite: false,
  hasCover: false,
  hasLyrics: false,
  createdAt: "2026-01-01T00:00:00Z",
};

let events: PlaybackEventInput[];
let tracker: ListeningTracker;

function typesOf(): string[] {
  return events.map((event) => event.type);
}

function lastOf(type: string): PlaybackEventInput {
  const found = events.filter((event) => event.type === type).at(-1);
  if (!found) throw new Error(`no ${type} event was recorded`);
  return found;
}

beforeEach(() => {
  events = [];
  tracker = createListeningTracker((event) => {
    events.push(event);
  });
});

it("checkpoints partial listening on pause without ending the attempt", () => {
  tracker.begin(song);
  for (let second = 1; second <= 15; second++) tracker.accumulate(second);
  tracker.checkpoint();
  expect(lastOf("trackPlayed").listenedSeconds).toBe(15);
  for (let second = 16; second <= 25; second++) tracker.accumulate(second);
  tracker.finish("trackCompleted");
  expect(lastOf("trackCompleted").listenedSeconds).toBe(25);
  tracker.checkpoint();
  expect(typesOf()).toEqual(["trackStarted", "trackPlayed", "trackCompleted"]);
});

describe("begin", () => {
  it("records the start", () => {
    tracker.begin(song);

    expect(typesOf()).toEqual(["trackStarted"]);
    expect(lastOf("trackStarted")).toMatchObject({
      trackId: "song",
      durationSeconds: 210,
    });
  });

  it("marks a repeat listen of the same track", () => {
    tracker.begin(song);
    tracker.finish("trackCompleted");
    tracker.begin(song);

    expect(typesOf()).toEqual(["trackStarted", "trackCompleted", "trackStarted", "trackReplayed"]);
  });

  it("does not mark a first listen of another track as a repeat", () => {
    tracker.begin(song);
    tracker.begin({ ...song, id: "other" });

    expect(typesOf()).toEqual(["trackStarted", "trackStarted"]);
  });
});

describe("accumulate", () => {
  it("counts steady playback", () => {
    tracker.begin(song);
    for (let second = 1; second <= 40; second += 1) tracker.accumulate(second);

    expect(lastOf("trackPlayed")).toMatchObject({ listenedSeconds: 30, positionSeconds: 30 });
  });

  it("does not count a seek as listening", () => {
    tracker.begin(song);
    tracker.accumulate(1);
    tracker.accumulate(120);
    tracker.finish("trackSkipped");

    expect(lastOf("trackSkipped")).toMatchObject({ listenedSeconds: 1, positionSeconds: 120 });
  });

  it("does not count backwards movement", () => {
    tracker.begin(song);
    tracker.accumulate(1.5);
    tracker.accumulate(0);
    tracker.finish("trackSkipped");

    expect(lastOf("trackSkipped")).toMatchObject({ listenedSeconds: 1 });
  });

  it("beats once per thirty listened seconds", () => {
    tracker.begin(song);
    for (let second = 1; second <= 90; second += 1) tracker.accumulate(second);

    expect(typesOf().filter((type) => type === "trackPlayed")).toHaveLength(3);
  });

  it("stays quiet when no track is playing", () => {
    tracker.accumulate(10);

    expect(events).toHaveLength(0);
  });
});

describe("finish", () => {
  it("does not turn a playback failure or interruption into a skip", () => {
    tracker.begin(song);
    tracker.accumulate(1);
    tracker.discard();
    tracker.finish("trackSkipped");
    expect(typesOf()).toEqual(["trackStarted"]);
    tracker.begin(song);
    tracker.accumulate(1);
    tracker.finish("trackCompleted");
    expect(lastOf("trackCompleted")).toMatchObject({ trackId: song.id, listenedSeconds: 1 });
    expect(typesOf()).not.toContain("trackReplayed");
  });

  it("reports whole seconds", () => {
    tracker.begin(song);
    tracker.accumulate(1.75);
    tracker.finish("trackCompleted");

    expect(lastOf("trackCompleted")).toMatchObject({
      listenedSeconds: 1,
      positionSeconds: 1,
      durationSeconds: 210,
    });
  });

  it("reports at most once per track", () => {
    tracker.begin(song);
    tracker.finish("trackCompleted");
    tracker.finish("trackCompleted");

    expect(typesOf().filter((type) => type === "trackCompleted")).toHaveLength(1);
  });

  it("starts the next track from zero", () => {
    tracker.begin(song);
    for (let second = 1; second <= 50; second += 1) tracker.accumulate(second);
    tracker.finish("trackSkipped");

    tracker.begin({ ...song, id: "other" });
    tracker.accumulate(1);
    tracker.finish("trackCompleted");

    expect(lastOf("trackCompleted")).toMatchObject({ trackId: "other", listenedSeconds: 1 });
  });
});

describe("record", () => {
  it("sends every event through the injected recorder", () => {
    const record = vi.fn();
    const own = createListeningTracker(record);

    own.begin(song);
    own.accumulate(1);
    own.finish("trackCompleted");

    expect(record).toHaveBeenCalledTimes(2);
  });
});

describe("historyThresholdFor", () => {
  it("does not count small seeks or restored positions as heard time", () => {
    tracker.begin(song);
    tracker.reposition(60);
    tracker.accumulate(61);
    tracker.reposition(62);
    expect(tracker.listenedSeconds()).toBe(1);
  });
  it("counts heard time separately from the position after seeking", () => {
    tracker.begin(song);
    tracker.accumulate(1);
    tracker.accumulate(2);
    tracker.accumulate(60);
    expect(tracker.listenedSeconds()).toBe(2);
    for (let at = 61; at <= 88; at += 1) tracker.accumulate(at);
    expect(tracker.listenedSeconds()).toBe(30);
  });

  it("uses the full threshold for a track long enough to reach it", () => {
    expect(historyThresholdFor(240)).toBe(30);
  });

  it("never asks for more than a short track can give", () => {
    expect(historyThresholdFor(12)).toBe(11);
  });

  it("keeps at least a second even for a track of no length at all", () => {
    expect(historyThresholdFor(0)).toBe(1);
  });
});

describe("source", () => {
  it("does not mistake an automatic radio return for a deliberate replay", () => {
    const radio = { ...song, id: "radio-return" };
    tagSource([radio.id], "radio");
    tracker.begin(radio);
    tracker.finish("trackCompleted");
    tracker.begin(radio);
    expect(typesOf()).toEqual(["trackStarted", "trackCompleted", "trackStarted"]);
  });

  it("travels with every event of a listen", () => {
    const tagged = { ...song, id: "tagged" };
    tagSource([tagged.id], "home:forYou");

    tracker.begin(tagged);
    tracker.accumulate(1);
    tracker.finish("trackSkipped");

    expect(events.map((event) => event.source)).toEqual(["home:forYou", "home:forYou"]);
  });

  it("stays unknown for a track nobody tagged", () => {
    tracker.begin({ ...song, id: "untagged" });

    expect(lastOf("trackStarted").source).toBeUndefined();
  });
});

it("sends playlist radio events with the session active when the track started", () => {
  tagSource([song.id], "radio:playlist", "playlist-session");
  tracker.begin(song);
  try {
    tagSource([song.id], "queue");
    tracker.finish("trackCompleted");
    expect(lastOf("trackStarted")).toMatchObject({
      source: "radio:playlist",
      sessionId: "playlist-session",
    });
    expect(lastOf("trackCompleted")).toMatchObject({
      source: "radio:playlist",
      sessionId: "playlist-session",
    });
  } finally {
    tagSource([song.id], "queue");
  }
});

it("carries an audible attempt through a Connect handoff, separately from a manual copy", async () => {
  const { packRadioEntries, unpackRadioEntries, withRadioEntry } = await import("./radioEntries");
  const recommended = withRadioEntry(song, {
    trackId: song.id,
    impressionId: "offer",
    mode: "autoplay",
    sessionId: "station",
  });
  tracker.begin(recommended, true);
  expect(events).toHaveLength(0);
  tracker.activate();
  tracker.accumulate(1);
  tracker.accumulate(2);
  const state = JSON.parse(JSON.stringify(packRadioEntries([recommended, song], null)));
  const [received, manual] = unpackRadioEntries([song, song], state);
  tracker.accumulate(2.5);
  tracker.checkpoint();
  const sourceProgress = lastOf("trackPlayed");
  expect(sourceProgress.segmentListenedMs).toBe(2500);
  tracker.discard();
  const original = lastOf("trackStarted");
  tracker.begin(received);
  expect(lastOf("trackStarted")).toMatchObject({
    impressionId: "offer",
    attemptId: original.attemptId,
    eventId: original.eventId,
  });
  tracker.accumulate(1);
  tracker.finish("interrupted");
  expect(lastOf("trackPlayed")).toMatchObject({
    impressionId: "offer",
    listenedSeconds: 3,
    segmentListenedMs: 1000,
    endReason: "interrupted",
  });
  expect(lastOf("trackPlayed").segmentId).toBeTruthy();
  expect(lastOf("trackPlayed").segmentId).not.toBe(sourceProgress.segmentId);
  expect(typesOf()).not.toContain("trackSkipped");
  tracker.begin(manual);
  expect(lastOf("trackStarted").impressionId).toBeUndefined();
  tracker.begin(received);
  expect(lastOf("trackStarted").impressionId).toBeUndefined();
});

it("does not inherit an old Connect offer through an identical catalog track", async () => {
  const { packRadioEntries, radioEntry, unpackRadioEntries, withRadioEntry } =
    await import("./radioEntries");
  const track = withRadioEntry(song, { trackId: song.id, impressionId: "offer", mode: "personal" });
  const previous = packRadioEntries([track], { reasons: {}, mode: "personal" });
  const rebuilt = packRadioEntries([song], previous);
  expect(rebuilt?.entries).toBeUndefined();
  expect(radioEntry(unpackRadioEntries([track], rebuilt)[0])).toBeUndefined();
});
