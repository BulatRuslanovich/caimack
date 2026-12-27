// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryObserver } from "@tanstack/react-query";
import { expect, it } from "vitest";
import { browserWork, sourcesOpen } from "./MusicBrowserRuntime";

it("stops browser requests when source queries are disabled or unmounted, even with cached data", () => {
  const client = new QueryClient();
  const options = {
    queryKey: ["music-sources", false],
    queryFn: async () => [],
    staleTime: Infinity,
  };
  client.setQueryData(options.queryKey, []);
  const cache = client.getQueryCache();
  const observer = new QueryObserver(client, { ...options, enabled: false });
  const unsubscribe = observer.subscribe(() => {});
  expect(sourcesOpen(cache)).toBe(false);
  observer.setOptions({ ...options, enabled: true });
  expect(sourcesOpen(cache)).toBe(true);
  observer.setOptions({ ...options, enabled: false });
  expect(sourcesOpen(cache)).toBe(false);
  observer.setOptions({ ...options, enabled: true });
  unsubscribe();
  expect(sourcesOpen(cache)).toBe(false);
  client.clear();
});

it("keeps the bridge available only for unfinished browser imports away from search", () => {
  expect(browserWork(undefined)).toBe(false);
  expect(browserWork([{ state: "running", usesBrowser: false }])).toBe(false);
  for (const state of ["queued", "running", "waiting"] as const) {
    expect(browserWork([{ state, usesBrowser: true }])).toBe(true);
  }
  expect(
    browserWork([
      { state: "cancelled", usesBrowser: true },
      { state: "finished", usesBrowser: true },
    ]),
  ).toBe(false);
});
