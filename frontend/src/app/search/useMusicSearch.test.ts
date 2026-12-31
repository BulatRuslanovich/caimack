// SPDX-License-Identifier: AGPL-3.0-only

import { expect, it } from "vitest";
import type { MusicSource } from "@/integrations/music";
import { musicSearchMode, searchSources } from "./useMusicSearch";

const admin = { isAdmin: true, externalSearch: true, linkImport: true };
const playlist = "https://open.spotify.com/playlist/0123456789012345678901";

it("hides disabled services even when previously checked, keeping temporary filters visible", () => {
  const sources: MusicSource[] = ["hidden", "off", "ready", "token"].map((id) => ({
    id,
    name: id,
    capabilities: { tracks: true, albums: true, playlist: false, audio: true },
    status: id === "token" ? "needsToken" : "ready",
    audioStatus: "ready",
  }));
  const result = searchSources(sources, ["hidden"], { hidden: true, off: false }, null, false);
  expect(result.available).toEqual(sources.slice(1));
  expect(result.searchable).toEqual(sources.slice(1));
  expect(result.selected).toEqual([sources[2]]);
  expect(result.enabled("hidden")).toBe(false);
  expect(result.enabled("off")).toBe(false);
  expect(
    searchSources(
      sources,
      sources.map(({ id }) => id),
      {},
      "albums",
      false,
    ).searchable,
  ).toEqual([]);
});

it("keeps local tabs, non-admins and disabled searches independent of providers", () => {
  for (const tab of ["artists", "playlists", "audiobooks", "genres"] as const) {
    expect(musicSearchMode("Artist", tab, admin).loadSources).toBe(false);
  }
  expect(musicSearchMode("Artist", null, { ...admin, externalSearch: false }).loadSources).toBe(
    false,
  );
  expect(musicSearchMode("Artist", "tracks", { ...admin, isAdmin: false }).loadSources).toBe(false);
  expect(musicSearchMode(playlist, null, { ...admin, isAdmin: false }).musicLink).toBe(false);
});

it("loads providers only for an open filter or a searchable Unicode term", () => {
  for (const query of ["", "🎵", "a".repeat(201)]) {
    expect(musicSearchMode(query, null, admin).loadSources).toBe(false);
  }
  expect(musicSearchMode("", null, { ...admin, filterOpen: true }).loadSources).toBe(true);
  expect(musicSearchMode("🎵🎵", "albums", admin).loadSources).toBe(true);
});

it("allows a playlist and its manual match with external text search off", () => {
  const options = { ...admin, externalSearch: false };
  expect(musicSearchMode(playlist, null, options)).toMatchObject({
    playlistLink: true,
    loadSources: true,
  });
  expect(musicSearchMode("Artist", null, { ...options, reviewing: true }).loadSources).toBe(true);
  expect(
    musicSearchMode("Artist", null, { ...options, reviewing: true, linkImport: false }).loadSources,
  ).toBe(false);
});

it("never sends a disabled playlist link to a text provider", () => {
  for (const linkImport of [null, false]) {
    expect(musicSearchMode(playlist, null, { ...admin, linkImport })).toMatchObject({
      musicLink: true,
      playlistLink: false,
      loadSources: false,
    });
  }
});
