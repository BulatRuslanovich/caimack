// SPDX-License-Identifier: AGPL-3.0-only
import assert from "node:assert/strict";
import test from "node:test";
import { Catalog } from "../app/catalog.mjs";

test("offline previews and pages use the same search order and account revision", () => {
  const catalog = new Catalog(
    { get: () => undefined, entries: () => [] },
    "test",
    "user",
  );
  catalog.snapshot = {
    tracks: [
      { id: "a", title: "Alpha", artistName: "Echo" },
      { id: "b", title: "Echo (Remix)", artists: [{ name: "Guest" }] },
      { id: "c", title: "Echo" },
      { id: "d", title: "Ёлка — Снег" },
      { id: "e", title: "Satellite" },
      { id: "f", title: "Orbit (feat. Nova)" },
      { id: "g", title: "Echo [Remastered]" },
    ],
  };
  const find = (q, path = "") =>
    catalog.read(
      "/api/search" + path,
      new URLSearchParams({ q, limit: 1, pageSize: 1 }),
      "GET",
    );
  for (const [q, id] of [
    ["echo", "c"],
    ["echo remix", "b"],
    ["ЕЛКА  снег", "d"],
    ["guest", "b"],
    ["satelilte", "e"],
    ["orbit ft nova", "f"],
    ["echo remastered", "g"],
  ]) {
    assert.equal(find(q).top.track.id, id, q);
    assert.deepEqual(find(q).tracks, find(q, "/tracks").items);
  }
  assert.equal(find("echo", "/tracks").total, 4);
  for (const [q, id] of [
    ["guest", "b"],
    ["satelite", "e"],
  ]) {
    const page = catalog.read("/api/tracks", new URLSearchParams({ q }), "GET");
    assert.deepEqual(
      page.items.map((item) => item.id),
      [id],
    );
  }
  assert.deepEqual(find("🎵").tracks, []);
  catalog.snapshot = { tracks: [{ id: "h", title: "Echo" }] };
  catalog.projected = null;
  assert.equal(find("echo").top.track.id, "h");
});
