// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, expect, it, vi } from "vitest";
import { createSessionWriter, readPersistedPlayer } from "./usePlayerStorage";

afterEach(() => vi.unstubAllGlobals());

it("does not restore another user's queue or the legacy shared queue", () => {
  const privateQueue = JSON.stringify({ queue: [{ id: "private-alice-track" }], index: 0 });
  const data = new Map([
    ["music-streaming.player", privateQueue],
    ["music-streaming.player:alice", privateQueue],
  ]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key) ?? null,
      removeItem: (key: string) => data.delete(key),
    },
  });

  expect(readPersistedPlayer("bob")).toBeNull();
  expect(readPersistedPlayer(null)).toBeNull();
  expect(readPersistedPlayer("alice")?.queue[0].id).toBe("private-alice-track");
  expect(data.has("music-streaming.player")).toBe(false);
});

function sharedStorage() {
  const data = new Map([
    ["music-streaming.player:alice", JSON.stringify({ queue: [{ id: "a" }] })],
  ]);
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => data.get(key) ?? null,
      setItem: (key: string, value: string) => data.set(key, value),
      removeItem: (key: string) => data.delete(key),
    },
  });
  vi.stubGlobal("navigator", {});
  return readPersistedPlayer("alice")!;
}

it("ignores delayed writes from an old owner even after the new owner leaves", async () => {
  const snapshot = sharedStorage();
  const first = createSessionWriter("alice");
  const second = createSessionWriter("alice");
  await first.save(snapshot, "claim");
  first.checkpoint(18);
  expect(readPersistedPlayer("alice")?.position).toBe(18);

  await second.save({ ...snapshot, position: 30 }, "claim");
  second.checkpoint(42);
  first.checkpoint(99);
  await first.save({ ...snapshot, queue: [] }, "update");
  expect(readPersistedPlayer("alice")).toMatchObject({ queue: [{ id: "a" }], position: 42 });

  await first.save({ ...snapshot, queue: [], index: -1 }, "claim");
  second.checkpoint(80);
  await second.save(snapshot, "update");
  expect(readPersistedPlayer("alice")).toMatchObject({ queue: [], index: -1, position: 0 });
});

it("rejects a previous checkpoint when the same tab changes entries", async () => {
  const snapshot = sharedStorage();
  const writer = createSessionWriter("alice");
  await writer.save(snapshot, "claim");
  writer.checkpoint(60);
  await writer.save({ ...snapshot, position: 3 }, "update");
  expect(readPersistedPlayer("alice")?.position).toBe(3);
});

it("merges only the preference edited by a non-owner and retains the current checkpoint", async () => {
  const snapshot = sharedStorage();
  const first = createSessionWriter("alice");
  const second = createSessionWriter("alice");
  await first.save({ ...snapshot, repeat: "all" }, "claim");
  first.checkpoint(18);
  await second.save({ ...snapshot, muted: true, queue: [] }, "update", ["muted"]);
  expect(readPersistedPlayer("alice")).toMatchObject({
    repeat: "all",
    muted: true,
    queue: [{ id: "a" }],
    position: 18,
  });
  first.checkpoint(23);
  expect(readPersistedPlayer("alice")?.position).toBe(23);
});
