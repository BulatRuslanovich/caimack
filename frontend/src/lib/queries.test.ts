// SPDX-License-Identifier: AGPL-3.0-only

import {
  InfiniteQueryObserver,
  QueryClient,
  QueryObserver,
  type QueryKey,
} from "@tanstack/react-query";
import { describe, expect, it, vi } from "vitest";
import { api } from "./api";
import { DEFAULTS } from "./settingsWrites";
import { ApiError } from "./http";
import { WAVEFORM_VERSION } from "./waveform";
import { invalidateScopes, navigationPrefetch, prefetchRouteData, queries } from "./queries";
import { CARD_PAGE_SIZE } from "./pageSizes";
import type { Album, LibraryMap, Paged, YearRecap, YearStory } from "./types";

it("keeps the annual mix list per account after the cached story expires", async () => {
  const saved = new Map<string, Response>();
  const cache = {
    put: async (key: string, value: Response) => saved.set(key, value),
    match: async (key: string) => saved.get(key)?.clone(),
  };
  const caches = { open: async () => cache };
  const signedIn = (id: string) => ({
    cookie: "ms_session=" + btoa(JSON.stringify({ id, username: id })),
  });
  const data: YearRecap = {
    story: { year: 2026 } as YearStory,
    playlists: [{ year: 2026, id: "mix", trackCount: 2, hasCover: true }],
  };
  vi.useFakeTimers();
  vi.setSystemTime(new Date(2026, 11, 22));
  vi.stubGlobal("window", { caches });
  vi.stubGlobal("caches", caches);
  vi.stubGlobal("navigator", { onLine: true });
  vi.stubGlobal("document", signedIn("alice"));
  const recap = vi.spyOn(api, "yearRecap").mockResolvedValue(data);
  const mix = vi.spyOn(api, "playlist").mockRejectedValue(new TypeError("disconnected"));
  const client = new QueryClient();
  const load = () => {
    client.clear();
    return client.fetchQuery(queries.yearRecap());
  };
  try {
    expect(await load()).toEqual(data);
    expect(mix).toHaveBeenCalledWith("mix", expect.any(AbortSignal));
    vi.stubGlobal("navigator", { onLine: false });
    vi.setSystemTime(new Date(2027, 0, 15));
    expect(await load()).toEqual(data);
    vi.stubGlobal("document", signedIn("bob"));
    expect(await load()).toEqual({ story: null, playlists: [] });
    vi.stubGlobal("document", signedIn("alice"));
    vi.setSystemTime(new Date(2027, 1, 1));
    expect(await load()).toEqual({ ...data, story: null });
    expect(recap).toHaveBeenCalledTimes(1);
    expect(mix).toHaveBeenCalledTimes(1);
  } finally {
    client.clear();
    mix.mockRestore();
    recap.mockRestore();
    vi.unstubAllGlobals();
    vi.useRealTimers();
  }
});

describe("library navigation cache", () => {
  it("counts two characters in the same way as the catalog", () => {
    expect(queries.search("Ёж").enabled).toBe(true);
    expect(queries.search("🎵").enabled).toBe(false);
  });

  it("keeps a page while paging but drops it when the search changes", () => {
    const client = new QueryClient();
    const current = queries.tracks({ q: "echo", page: 1 });
    const page = { items: [], total: 3, totalPages: 3, pageSize: 1, page: 1 };
    client.setQueryData(current.queryKey, page);
    const observer = new QueryObserver(client, { ...current, enabled: false });
    const unsubscribe = observer.subscribe(() => {});
    try {
      observer.setOptions({ ...queries.tracks({ q: "echo", page: 2 }), enabled: false });
      expect(observer.getCurrentResult().data).toEqual(page);
      observer.setOptions({ ...queries.tracks({ q: "nova", page: 1 }), enabled: false });
      expect(observer.getCurrentResult().data).toBeUndefined();
    } finally {
      unsubscribe();
      client.clear();
    }
  });

  it("cancels the previous search when typing moves the observer to another term", () => {
    const client = new QueryClient();
    const request = vi.spyOn(api, "search").mockImplementation(() => new Promise(() => {}));
    const observer = new QueryObserver(client, queries.search("echo"));
    const unsubscribe = observer.subscribe(() => {});
    try {
      observer.setOptions(queries.search("echo remix"));
      expect(request.mock.calls[0][2]?.aborted).toBe(true);
      expect(request.mock.calls[1][2]?.aborted).toBe(false);
    } finally {
      unsubscribe();
      client.clear();
      request.mockRestore();
    }
  });

  it("warms only bounded full details and forwards cancellation", async () => {
    const client = new QueryClient();
    const request = vi.spyOn(api, "playlist").mockImplementation(() => new Promise(() => {}));
    try {
      await prefetchRouteData(client, "/playlists/big", 501);
      await prefetchRouteData(client, "/playlists/unknown");
      expect(request).not.toHaveBeenCalled();
      const pending = prefetchRouteData(client, "/playlists/small", 500);
      expect(request).toHaveBeenCalledTimes(1);
      await client.cancelQueries();
      await pending;
      expect(request.mock.calls[0][1]?.aborted).toBe(true);
    } finally {
      request.mockRestore();
      client.clear();
    }
  });
  it.each(["asc", "desc"] as const)(
    "keeps year sorting %s across album pages",
    async (direction) => {
      const client = new QueryClient();
      const request = vi.spyOn(api, "albums").mockImplementation(async (params) => ({
        items: [],
        total: 120,
        page: params.page ?? 1,
        pageSize: CARD_PAGE_SIZE,
        totalPages: 2,
      }));
      try {
        const options = queries.albumsFeed({ sort: "release", direction, q: "example" });
        await client.fetchInfiniteQuery({ ...options, pages: 2 });
        expect(
          request.mock.calls.map(([params]) => ({
            page: params.page,
            sort: params.sort,
            direction: params.direction,
            q: params.q,
          })),
        ).toEqual([
          { page: 1, sort: "release", direction, q: "example" },
          { page: 2, sort: "release", direction, q: "example" },
        ]);
        expect(options.queryKey).not.toEqual(
          queries.albumsFeed({
            sort: "release",
            direction: direction === "asc" ? "desc" : "asc",
            q: "example",
          }).queryKey,
        );
        expect(options.queryKey).not.toEqual(
          queries.albumsFeed({ sort: "title", q: "example" }).queryKey,
        );
        expect(options.queryKey).not.toEqual(
          queries.albumsFeed({ sort: "recent", q: "example" }).queryKey,
        );
      } finally {
        request.mockRestore();
        client.clear();
      }
    },
  );

  it("prefetches the filtered feed used by a Search category link", async () => {
    const client = new QueryClient({ defaultOptions: { queries: { staleTime: 300_000 } } });
    const page = { items: [], total: 0, page: 1, pageSize: CARD_PAGE_SIZE, totalPages: 0 };
    const request = vi.spyOn(api, "artists").mockResolvedValue(page);
    try {
      await prefetchRouteData(client, "/search?tab=artists&q=road%20trip");
      const result = await client.fetchInfiniteQuery(queries.artistsFeed({ q: "road trip" }));
      expect(result.pages).toEqual([page]);
      expect(request).toHaveBeenCalledOnce();
    } finally {
      request.mockRestore();
      client.clear();
    }
  });

  it("warms the saved library and reuses that data when returning to Saved", async () => {
    const client = new QueryClient({ defaultOptions: { queries: { staleTime: 300_000 } } });
    const saved = vi.spyOn(api, "savedLibrary").mockResolvedValue([]);
    const folders = vi.spyOn(api, "libraryFolders").mockResolvedValue([]);
    const order = vi.spyOn(api, "libraryOrder").mockResolvedValue({});
    const favorites = vi
      .spyOn(api, "favorites")
      .mockResolvedValue({ items: [], total: 0, page: 1, pageSize: 1, totalPages: 0 });
    try {
      await navigationPrefetch["/library"](client);
      await Promise.all([
        client.fetchQuery(queries.savedLibrary()),
        client.fetchQuery(queries.libraryFolders()),
        client.fetchQuery(queries.libraryOrder()),
        client.fetchQuery(queries.favorites({ page: 1, pageSize: 1 })),
      ]);
      for (const request of [saved, folders, order, favorites])
        expect(request).toHaveBeenCalledOnce();
    } finally {
      vi.restoreAllMocks();
      client.clear();
    }
  });

  it("keeps loaded album pages while fetching page one of a new filter", async () => {
    const client = new QueryClient({ defaultOptions: { queries: { staleTime: 300_000 } } });
    const cached = {
      pages: [{ items: [], total: 120, page: 2, pageSize: CARD_PAGE_SIZE, totalPages: 2 }],
      pageParams: [2],
    };
    client.setQueryData(queries.albumsFeed().queryKey, cached);
    let complete!: (page: Paged<Album>) => void;
    const request = vi.spyOn(api, "albums").mockImplementation(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const observer = new InfiniteQueryObserver(client, queries.albumsFeed());
    const unsubscribe = observer.subscribe(() => {});
    try {
      observer.setOptions(queries.albumsFeed({ q: "new" }));
      expect(observer.getCurrentResult().isPlaceholderData).toBe(true);
      expect(observer.getCurrentResult().data).toBe(cached);
      expect(request).toHaveBeenCalledWith(
        { page: 1, pageSize: CARD_PAGE_SIZE, recentFirst: false, q: "new" },
        expect.any(AbortSignal),
      );
      complete({ items: [], total: 0, page: 1, pageSize: CARD_PAGE_SIZE, totalPages: 0 });
      await vi.waitFor(() => expect(observer.getCurrentResult().isPlaceholderData).toBe(false));
      expect(observer.getCurrentResult().data?.pageParams).toEqual([1]);
    } finally {
      unsubscribe();
      request.mockRestore();
      client.clear();
    }
  });
});

describe("waveform analysis upgrades", () => {
  it("discards cached peaks when audio changes under the same track ID", async () => {
    const client = new QueryClient();
    const request = vi
      .spyOn(api, "waveform")
      .mockResolvedValueOnce({ peaks: [42], version: WAVEFORM_VERSION })
      .mockRejectedValueOnce(new ApiError(404, "Not ready"));
    try {
      expect(await client.fetchQuery(queries.waveform("track", "old"))).toEqual([42]);
      expect(await client.fetchQuery(queries.waveform("track", "new"))).toBeNull();
      expect(request).toHaveBeenLastCalledWith("track", "new");
    } finally {
      request.mockRestore();
      client.clear();
    }
  });

  it.each(["not ready", "obsolete"])(
    "refetches a %s waveform instead of caching it forever",
    async (state) => {
      const client = new QueryClient();
      const request = vi.spyOn(api, "waveform");
      if (state === "not ready") request.mockRejectedValueOnce(new ApiError(404, "Not ready"));
      else request.mockResolvedValueOnce({ peaks: [255, 255, 255], version: WAVEFORM_VERSION - 1 });
      request.mockResolvedValue({ peaks: [20, 120, 240], version: WAVEFORM_VERSION });
      try {
        const options = queries.waveform("track");
        expect(await client.fetchQuery(options)).toBeNull();
        expect(await client.fetchQuery(options)).toEqual([20, 120, 240]);
        expect(await client.fetchQuery(options)).toEqual([20, 120, 240]);
        expect(request).toHaveBeenCalledTimes(2);
      } finally {
        request.mockRestore();
        client.clear();
      }
    },
  );
});

describe("track metadata refresh", () => {
  it("stops automatic retries for missing lyrics and detects new lyrics on refresh", async () => {
    const client = new QueryClient();
    const options = queries.lyrics("track");
    const observer = new QueryObserver(client, options);
    const interval = options.refetchInterval;
    if (typeof interval !== "function") throw new Error("Missing lyrics refresh policy");
    const request = vi.spyOn(api, "lyrics").mockResolvedValue(null);
    try {
      for (const expected of [15000, 15000, 15000, false]) {
        await observer.refetch();
        expect(interval(observer.getCurrentQuery())).toBe(expected);
      }
      const manual = { trackId: "track", source: "Manual" as const, lines: [], plain: "New text" };
      request.mockResolvedValueOnce(manual);
      expect((await observer.refetch()).data).toEqual(manual);
      expect(interval(observer.getCurrentQuery())).toBe(false);
    } finally {
      request.mockRestore();
      client.clear();
    }
  });
});

describe("library map refresh", () => {
  it("does not start a map build on navigation intent", async () => {
    const client = new QueryClient();
    const request = vi.spyOn(api, "libraryMap").mockResolvedValue({ points: [], totalTracks: 0 });
    try {
      await prefetchRouteData(client, "/map");
      expect(request).not.toHaveBeenCalled();
      await client.fetchQuery(queries.libraryMap());
      await client.fetchQuery(queries.libraryMap());
      expect(request).toHaveBeenCalledOnce();
    } finally {
      request.mockRestore();
      client.clear();
    }
  });

  it("keeps the default map and 3D projection in separate caches", () => {
    expect(queries.libraryMap().queryKey).toEqual(["libraryMap"]);
    expect(queries.libraryMap("3d").queryKey).toEqual(["libraryMap", "3d"]);
  });

  it.each([
    { count: 0, total: 0, updating: false, interval: false },
    { count: 0, total: 0, updating: true, interval: 2_000 },
    { count: 0, total: 40, updating: false, interval: 15_000 },
    { count: 0, total: 40, updating: true, interval: 2_000 },
    { count: 0, total: 10000, updating: false, deferred: true, interval: false },
    { count: 36, total: 10000, updating: false, deferred: true, interval: false },
    { count: 36, total: 40, updating: true, interval: 15_000 },
    { count: 36, total: 40, updating: false, interval: 60_000 },
    { count: 40, total: 40, updating: false, interval: false },
  ])(
    "refreshes $count/$total tracks with updating=$updating",
    ({ count, total, updating, deferred, interval }) => {
      const client = new QueryClient();
      const options = queries.libraryMap();
      client.setQueryData(options.queryKey, {
        points: Array.from({ length: count }, (_, i) => ({
          id: String(i),
          x: 0.5,
          y: 0.5,
          title: "Song",
          artist: "Artist",
          hasCover: false,
          plays: 0,
        })),
        totalTracks: total,
        updating,
        deferredReason: deferred ? "tooLarge" : undefined,
      } satisfies LibraryMap);
      const query = new QueryObserver(client, options).getCurrentQuery();
      expect(typeof options.refetchInterval).toBe("function");
      if (typeof options.refetchInterval === "function") {
        expect(options.refetchInterval(query)).toBe(interval);
      }
      client.clear();
    },
  );
});

describe("favorite cache invalidation", () => {
  it("refetches an active view once when several changed scopes include it", async () => {
    const client = new QueryClient();
    const queryKey = queries.savedLibrary().queryKey;
    client.setQueryData(queryKey, []);
    const queryFn = vi.fn().mockResolvedValue([]);
    const observer = new QueryObserver(client, { queryKey, queryFn, staleTime: Infinity });
    const unsubscribe = observer.subscribe(() => {});
    try {
      await invalidateScopes(client, ["library", "playlists", "favorites", "history"]);
      expect(queryFn).toHaveBeenCalledOnce();
    } finally {
      unsubscribe();
      client.clear();
    }
  });

  it("marks every cached track view stale, including inactive pages", async () => {
    const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity } } });
    const keys: QueryKey[] = [
      queries.favorites({ page: 1 }).queryKey,
      queries.tracks({ page: 1 }).queryKey,
      queries.album("album").queryKey,
      queries.artist("artist", 2).queryKey,
      queries.artist("artist").queryKey,
      queries.playlist("playlist").queryKey,
      queries.genreTracks("genre", { page: 1 }).queryKey,
      queries.search("song").queryKey,
      queries.searchTab("tracks", "song", { page: 1 }).queryKey,
      queries.history({ page: 1 }).queryKey,
      queries.recentlyPlayed({ page: 1 }).queryKey,
      queries.duplicates().queryKey,
      queries.yearRecap().queryKey,
      queries.recap().queryKey,
      queries.homeFeed().queryKey,
      queries.homeMix("daily").queryKey,
      queries.libraryOverview().queryKey,
    ];
    for (const key of keys) client.setQueryData(key, {});
    client.setQueryData(queries.settings().queryKey, DEFAULTS);

    await invalidateScopes(client, ["favorites"]);

    for (const key of keys)
      expect(client.getQueryState(key)?.isInvalidated, JSON.stringify(key)).toBe(true);
    expect(client.getQueryState(queries.settings().queryKey)?.isInvalidated).toBe(false);
    client.clear();
  });
});
