// SPDX-License-Identifier: AGPL-3.0-only

import { expect, it, vi } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { importsQuery, isMusicLink, musicApi, refreshImports, searchMusic } from "./music";
import { fetchWithSession, request } from "@/lib/http";

vi.mock("@/lib/http", () => ({ API_BASE: "/api", fetchWithSession: vi.fn(), request: vi.fn() }));

vi.mock("./yandex/yandexMusic", () => ({ yandexMusicToken: () => "fixture-token" }));

it("routes pasted web links to the shared import instead of text search", () => {
  expect(
    isMusicLink("https://open.spotify.com/intl-de/playlist/0123456789012345678901?si=test"),
  ).toBe(true);
  expect(isMusicLink("https://music.yandex.ru/users/user/playlists/3")).toBe(true);
  expect(isMusicLink("https://vk.com/music/playlist/-1_4")).toBe(true);
  expect(isMusicLink("Last Christmas Wham!")).toBe(false);
  expect(isMusicLink("file:///tmp/playlist")).toBe(false);
});

it("delivers one source while the next source is still streaming", async () => {
  const bytes = new TextEncoder();
  let feed!: ReadableStreamDefaultController<Uint8Array>;
  const stream = new ReadableStream<Uint8Array>({
    start: (controller) => {
      feed = controller;
    },
  });
  vi.mocked(fetchWithSession).mockResolvedValue(new Response(stream));
  const events: string[] = [];
  const first = Promise.withResolvers<void>();
  const search = searchMusic(
    "Artist Window",
    ["vk", "yandex"],
    new AbortController().signal,
    (event) => {
      events.push(event.source);
      first.resolve();
    },
  );
  feed.enqueue(bytes.encode('{"source":"vk","groups":[]}' + "\n" + '{"source":'));
  await first.promise;
  expect(events).toEqual(["vk"]);
  feed.enqueue(bytes.encode('"yandex","groups":[]}' + "\n"));
  feed.close();
  await search;
  expect(events).toEqual(["vk", "yandex"]);
});

it("reads history without reconnecting and sends the token only in headers on retry", async () => {
  await musicApi.list();
  expect(request).toHaveBeenLastCalledWith("/music/imports", { signal: undefined });
  await musicApi.retry("job");
  expect(request).toHaveBeenLastCalledWith("/music/imports/job/retry", {
    method: "POST",
    headers: { "x-yandex-music-token": "fixture-token" },
  });
});

it("keeps successful search groups after an independent provider fails", async () => {
  const events = [
    { source: "yandex", error: "Token expired" },
    { source: "soundcloud", groups: [[{ source: "soundcloud", id: "second" }]] },
  ];
  vi.mocked(fetchWithSession).mockResolvedValueOnce(
    new Response(events.map((event) => JSON.stringify(event)).join("\n")),
  );
  const received: unknown[] = [];
  await searchMusic(
    "Artist Song",
    ["yandex", "soundcloud"],
    new AbortController().signal,
    (event) => received.push(event),
  );
  expect(received).toEqual(events);
});

it("refreshes persisted import state when the search screen has already closed", async () => {
  const client = new QueryClient();
  client.setQueryData(importsQuery.queryKey, []);
  const waiting = [{ id: "partial", state: "waiting", usesBrowser: true, done: 2, total: 3 }];
  vi.mocked(request).mockResolvedValueOnce(waiting);
  await refreshImports(client);
  expect(client.getQueryData(importsQuery.queryKey)).toEqual(waiting);
  client.clear();
});
