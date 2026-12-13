// SPDX-License-Identifier: AGPL-3.0-only

import "fake-indexeddb/auto";
import { IDBFactory, IDBObjectStore } from "fake-indexeddb";
import { queueRanks, restorePlaybackOrder } from "./playerQueue";
import { queueEntries, queueEntryKey } from "./queueEntries";
import { radioEntry, withRadioEntry } from "./radioEntries";
import { beforeEach, afterEach, expect, it, vi } from "vitest";
import { updateSession } from "./playerDatabase";
import { checkedTracks } from "./playbackTracks";
import { createSessionWriter } from "./usePlayerStorage";

beforeEach(() => vi.stubGlobal("indexedDB", new IDBFactory()));
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

const track = (id: string) => ({
  id,
  title: "Title",
  artistId: "artist",
  artistName: "Name",
  durationSeconds: 30,
});
const read = () => createSessionWriter("alice").restore();

it.each([
  { queue: [null], index: 0 },
  { queue: [track("a")], index: 0.5 },
  { queue: [track("a")], index: 1 },
  { queue: [{ id: "a" }], index: 0 },
  { queue: [track("a"), { ...track("b"), artists: [null] }], index: 0 },
])("drops malformed legacy queues but retains independent preferences %#", async (invalid) => {
  const data = JSON.stringify({
    ...invalid,
    volume: 0.4,
    muted: true,
    position: 23,
    repeat: "all",
  });
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => (key.endsWith(":alice") ? data : null),
      removeItem: vi.fn(),
      setItem: vi.fn(),
    },
  });
  expect(await read()).toMatchObject({
    queue: [],
    index: -1,
    position: 0,
    volume: 0.4,
    muted: true,
    repeat: "all",
  });
});

it("validates stored chunks, time and gain independently", async () => {
  await sharedStorage();
  await updateSession("alice", async (tx, cursor) => {
    await tx
      .objectStore("sessions")
      .put({ ...cursor!, position: Infinity, volume: 2, muted: true }, "alice");
  });
  expect(await read()).toMatchObject({ index: 0, position: 0, volume: 1, muted: true });
  await updateSession("alice", async (tx) => {
    const chunks = tx.objectStore("chunks");
    const value = await chunks.get(["alice", 0]);
    value!.entries[0].track = 42;
    await chunks.put(value!, ["alice", 0]);
  });
  expect(await read()).toMatchObject({ queue: [], index: -1, muted: true });
});
it("rejects malformed entries before API lists reach playback", () => {
  expect(() => checkedTracks([null as never])).toThrow();
  expect(() => checkedTracks([{ ...track("a"), durationSeconds: NaN } as never])).toThrow();
});

it("does not restore another user's queue or the legacy shared queue", async () => {
  const privateQueue = JSON.stringify({ queue: [track("private-alice-track")], index: 0 });
  const data = new Map([
    ["music-streaming.player", privateQueue],
    ["music-streaming.player:alice", privateQueue],
  ]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key) ?? null,
      setItem: (key: string, value: string) => data.set(key, value),
      removeItem: (key: string) => data.delete(key),
    },
  });

  expect(await createSessionWriter("bob").restore()).toBeNull();
  expect((await read())?.queue[0].id).toBe("private-alice-track");
  expect(data.has("music-streaming.player")).toBe(false);
  expect(data.has("music-streaming.player:alice")).toBe(false);
  expect((await read())?.queue[0].id).toBe("private-alice-track");
  expect(await createSessionWriter("bob").restore()).toBeNull();
});

async function sharedStorage() {
  const data = new Map([["music-streaming.player:alice", JSON.stringify({ queue: [track("a")] })]]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key) ?? null,
      setItem: (key: string, value: string) => data.set(key, value),
      removeItem: (key: string) => data.delete(key),
    },
  });
  vi.stubGlobal("navigator", {});
  return (await read())!;
}

it("ignores delayed writes from an old owner even after the new owner leaves", async () => {
  const snapshot = await sharedStorage();
  const first = createSessionWriter("alice");
  const second = createSessionWriter("alice");
  await first.save(snapshot, "claim");
  first.checkpoint(18);
  expect((await read())?.position).toBe(18);

  await second.save({ ...snapshot, position: 30 }, "claim");
  second.checkpoint(42);
  first.checkpoint(99);
  await first.save({ ...snapshot, queue: [] }, "update");
  expect(await read()).toMatchObject({ queue: [{ id: "a" }], position: 42 });

  await first.save({ ...snapshot, queue: [], index: -1 }, "claim");
  second.checkpoint(80);
  await second.save(snapshot, "update");
  expect(await read()).toMatchObject({ queue: [], index: -1, position: 0 });
});

it("rejects a previous checkpoint when the same tab changes entries", async () => {
  const snapshot = await sharedStorage();
  const writer = createSessionWriter("alice");
  await writer.save(snapshot, "claim");
  writer.checkpoint(60);
  await writer.save({ ...snapshot, position: 3 }, "update");
  expect((await read())?.position).toBe(3);
});

it("merges only the preference edited by a non-owner and retains the current checkpoint", async () => {
  const snapshot = await sharedStorage();
  const first = createSessionWriter("alice");
  const second = createSessionWriter("alice");
  await first.save({ ...snapshot, repeat: "all" }, "claim");
  first.checkpoint(18);
  await second.save({ ...snapshot, muted: true, queue: [] }, "update", ["muted"]);
  expect(await read()).toMatchObject({
    repeat: "all",
    muted: true,
    queue: [{ id: "a" }],
    position: 18,
  });
  first.checkpoint(23);
  expect((await read())?.position).toBe(23);
});

it("keeps the same unshuffle order across reload with duplicates, removals and insertions", async () => {
  const snapshot = await sharedStorage();
  const entries = queueEntries(
    ["a", "b", "a", "c", "d", "e", "extra", "a"].map((id) => ({
      ...snapshot.queue[0],
      id,
    })),
  );
  const originalRanks = queueRanks(entries.slice(0, 6));
  const [a, b, copy, c, , e, extra, extraCopy] = entries;
  const queue = [c, copy, extra, b, a, extraCopy, e];
  const index = 1;
  const before = restorePlaybackOrder(queue, index, originalRanks);
  expect(before.queue.map(queueEntryKey)).toEqual(
    [c, copy, e, a, b, extra, extraCopy].map(queueEntryKey),
  );
  await createSessionWriter("alice").save(
    { ...snapshot, queue, shuffle: true, index, originalRanks },
    "claim",
  );
  const saved = (await read())!;
  expect(saved.originalRanks?.size).toBe(5);
  const after = restorePlaybackOrder(saved.queue, saved.index, saved.originalRanks!);
  expect(after.index).toBe(index);
  expect(after.queue.map(queueEntryKey)).toEqual(before.queue.map(queueEntryKey));
});

it("uses the visible order for old shuffled chunks without ranks", async () => {
  const snapshot = await sharedStorage();
  const queue = queueEntries(["a", "d", "b", "c"].map((id) => ({ ...snapshot.queue[0], id })));
  await createSessionWriter("alice").save({ ...snapshot, queue, shuffle: true }, "claim");
  const saved = (await read())!;
  expect(saved.originalRanks).toEqual(queueRanks(queue));
  expect(
    restorePlaybackOrder(saved.queue, 0, saved.originalRanks!).queue.map(queueEntryKey),
  ).toEqual(queue.map(queueEntryKey));
});

it("round-trips 100,000 occurrences and never clones queue chunks for cursor updates", async () => {
  const snapshot = await sharedStorage();
  const writer = createSessionWriter("alice");
  const queue = queueEntries(
    Array.from({ length: 100_000 }, (_, i) => ({
      ...snapshot.queue[0],
      id: String(i),
      title: "Track " + i,
      artistId: "artist",
      artistName: "Artist",
      albumId: "album",
      albumTitle: "Album",
    })),
  );
  const warn = vi.fn();
  const originalRanks = queueRanks(queue);
  const saved = { ...snapshot, queue: queue.slice().reverse(), shuffle: true, originalRanks };
  await writer.save(saved, "claim");
  const put = vi.spyOn(IDBObjectStore.prototype, "put");
  await writer.save({ ...saved, volume: 0.3 }, "update", ["volume"]);
  await writer.save({ ...saved, index: 99_999 }, "update");
  for (const position of [10, 20, 30]) writer.checkpoint(position);
  expect(put.mock.contexts.map((store) => (store as IDBObjectStore).name)).toEqual([
    "sessions",
    "sessions",
  ]);
  const restored = await createSessionWriter("alice", warn).restore();
  expect(warn).not.toHaveBeenCalled();
  expect(restored?.queue.length).toBe(queue.length);
  expect(restored?.originalRanks?.get(queueEntryKey(queue[0]))).toBe(0);
  expect(restored?.originalRanks?.get(queueEntryKey(queue[99_999]))).toBe(99_999);
  expect(restored?.queue[0]).toMatchObject({
    title: "Track 99999",
    artistName: "Artist",
    albumTitle: "Album",
  });
  expect(restored?.index).toBe(99_999);
  expect(restored?.position).toBe(30);
}, 30_000);

it("preserves duplicate entry keys and radio attempts independently", async () => {
  const snapshot = await sharedStorage();
  const writer = createSessionWriter("alice");
  const queue = queueEntries(
    ["one", "two"].map((impressionId) =>
      withRadioEntry(
        { ...snapshot.queue[0], id: "b" },
        { trackId: "b", impressionId, mode: "personal" },
      ),
    ),
  );
  const radioSession = { mode: "personal" as const, reasons: {}, sessionId: "session" };
  await writer.save({ ...snapshot, queue, radioSession }, "claim");
  radioEntry(queue[0])!.finished = true;
  await writer.save({ ...snapshot, queue, radioSession, index: 1 }, "update");
  radioEntry(queue[1])!.listenedSeconds = 12;
  writer.checkpoint(15);
  const restored = (await read())!;
  expect(restored.queue.map(queueEntryKey)).toEqual(queue.map(queueEntryKey));
  expect(new Set(restored.queue.map(queueEntryKey)).size).toBe(2);
  expect(restored.queue.map(radioEntry)).toEqual(queue.map(radioEntry));
  expect(restored.radioSession).toEqual(radioSession);
});

it("rolls back a partially written queue on quota failure and warns once", async () => {
  const snapshot = await sharedStorage();
  const warn = vi.fn();
  const writer = createSessionWriter("alice", warn);
  await writer.save(snapshot, "claim");
  writer.checkpoint(27);
  const put = IDBObjectStore.prototype.put;
  vi.spyOn(IDBObjectStore.prototype, "put").mockImplementation(function (
    this: IDBObjectStore,
    value,
    key,
  ) {
    if (this.name === "chunks" && Array.isArray(key) && typeof key[1] === "number" && key[1] > 0)
      throw new DOMException("full", "QuotaExceededError");
    return put.call(this, value, key);
  });
  const next = { ...snapshot, queue: Array(1024).fill(snapshot.queue[0]), position: 100 };
  await writer.save(next, "claim");
  await writer.save(next, "update");
  writer.checkpoint(109, next);
  expect(warn).toHaveBeenCalledTimes(1);
  expect(await read()).toMatchObject({ queue: [{ id: "a" }], position: 27 });
});

it("keeps the legacy queue and matching checkpoint if IndexedDB is unavailable", async () => {
  const value = JSON.stringify({ queue: [track("legacy")], owner: "first", revision: 5 });
  const data = new Map([
    ["music-streaming.player:alice", value],
    [
      "music-streaming.player:alice:position",
      JSON.stringify({ owner: "first", revision: 5, position: 23 }),
    ],
  ]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key),
      removeItem: (key: string) => data.delete(key),
    },
  });
  vi.stubGlobal("indexedDB", undefined);
  const warn = vi.fn();
  const writer = createSessionWriter("alice", warn);
  const snapshot = (await writer.restore())!;
  expect(snapshot.position).toBe(23);
  await writer.save(snapshot, "claim");
  expect(warn).toHaveBeenCalledTimes(1);
  expect(data.get("music-streaming.player:alice")).toBe(value);
});

it("retains the previous queue if the transaction aborts before the cursor commits", async () => {
  const snapshot = await sharedStorage();
  const warn = vi.fn();
  const writer = createSessionWriter("alice", warn);
  const put = IDBObjectStore.prototype.put;
  vi.spyOn(IDBObjectStore.prototype, "put").mockImplementation(function (
    this: IDBObjectStore,
    value,
    key,
  ) {
    const request = put.call(this, value, key);
    if (this.name === "sessions") this.transaction.abort();
    return request;
  });
  await writer.save({ ...snapshot, queue: [], index: -1 }, "claim");
  expect(warn).toHaveBeenCalledTimes(1);
  expect(await read()).toMatchObject({ queue: [{ id: "a" }], index: 0 });
});

it("retains the old local snapshot until migration commits", async () => {
  const legacy = JSON.stringify({ queue: [track("a")], owner: "legacy", revision: 1 });
  const data = new Map([
    ["music-streaming.player:alice", legacy],
    [
      "music-streaming.player:alice:position",
      JSON.stringify({ owner: "legacy", revision: 1, position: 47 }),
    ],
  ]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key) ?? null,
      setItem: (key: string, value: string) => data.set(key, value),
      removeItem: (key: string) => data.delete(key),
    },
  });
  const warn = vi.fn();
  vi.spyOn(IDBObjectStore.prototype, "put").mockImplementationOnce(() => {
    throw new DOMException("full", "QuotaExceededError");
  });
  const writer = createSessionWriter("alice", warn);
  const restored = (await writer.restore())!;
  expect(restored.position).toBe(47);
  expect(warn).toHaveBeenCalledOnce();
  await writer.save({ ...restored, volume: 0.3 }, "update", ["volume"]);
  expect(data.get("music-streaming.player:alice")).toBe(legacy);
  expect(await read()).toMatchObject({ queue: [{ id: "a" }], position: 47 });
  expect(data.has("music-streaming.player:alice")).toBe(false);
  expect((await read())?.position).toBe(47);
});
