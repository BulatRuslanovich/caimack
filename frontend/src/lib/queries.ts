// SPDX-License-Identifier: AGPL-3.0-only

import { api, type SearchTab } from "@/lib/api";
import { settingsOptions } from "./settingsWrites";
import { ApiError, GATEWAY_STATUSES } from "@/lib/http";
import { isDesktop } from "@/desktop/runtime";
import { cachePageShell } from "@/lib/serviceWorker";
import { readSessionHint } from "@/lib/session/sessionHint";
import { WAVEFORM_VERSION } from "@/lib/waveform";
import { CARD_PAGE_SIZE, TRACK_PAGE_SIZE } from "@/lib/pageSizes";
import { isCatalogTab, type CatalogTab } from "@/lib/searchNavigation";
import type {
  ArtistDetail,
  HomeMixSlug,
  MapProjection,
  PageParams,
  SortDirection,
  Paged,
  Track,
  TrackListParams,
  YearRecap,
} from "@/lib/types";
import {
  infiniteQueryOptions,
  keepPreviousData,
  matchQuery,
  queryOptions,
  type PlaceholderDataFunction,
  type QueryClient,
} from "@tanstack/react-query";

function keepPreviousOf<TData>(id: string | null): PlaceholderDataFunction<TData> {
  return (previous, query) => (query?.queryKey[1] === id ? previous : undefined);
}

export function isSearchable(value: string) {
  return Array.from(value.trim()).length >= 2;
}

// An unfiltered library can stay visible during the first search. Once a
// term has been applied, never show its matches for a different term.
function canKeepCatalogPage(key: readonly unknown[] | undefined, q?: string) {
  const previous = key?.at(-1) as { q?: string } | undefined;
  return !previous?.q || previous.q === q;
}
const DETAIL_GC_MS = 10 * 60_000;
const SEARCH_GC_MS = 2 * 60_000;
const MAX_PREFETCH_TRACKS = 500;
const popularSearchKey = ["search", "popular", "start"] as const;

// Mutations invalidate their own data. A visible screen also catches changes
// made on another device without requiring a navigation.
export const BACKGROUND_REFRESH_MS = 120_000;
const onReturn = { staleTime: 15_000, refetchOnWindowFocus: true };

function metadataRetry(state: { status: string; dataUpdateCount: number }) {
  return state.status === "success" && state.dataUpdateCount < 4 ? 15_000 : false;
}

// The service worker only caches GETs. The annual story is returned by a POST.
async function loadYearRecap(signal: AbortSignal): Promise<YearRecap> {
  const owner =
    !isDesktop && typeof window !== "undefined" && "caches" in window && readSessionHint()?.id;
  const key = owner && `/__caimack/year-recap/${encodeURIComponent(owner)}`;
  const cache = key && (await caches.open("caimack-data-v2").catch(() => null));
  if (cache && key && !navigator.onLine) {
    const saved = await cache.match(key);
    return saved ? cachedYearRecap(await saved.json()) : { story: null, playlists: [] };
  }
  try {
    const recap = await api.yearRecap(signal);
    if (cache && key) await cache.put(key, Response.json(recap)).catch(() => {});
    return isDesktop ? cachedYearRecap(recap) : recap;
  } catch (error) {
    signal.throwIfAborted();
    const unavailable =
      error instanceof TypeError ||
      (error instanceof ApiError && GATEWAY_STATUSES.has(error.status));
    const saved = unavailable && cache && key && (await cache.match(key));
    if (!saved) throw error;
    return cachedYearRecap(await saved.json());
  }
}

// Keep archived mixes visible when a disconnected client leaves story season.
function cachedYearRecap(recap: YearRecap): YearRecap {
  if (!recap.story) return recap;
  const year = recap.story.year;
  const now = new Date();
  const active = now >= new Date(year, 11, 1) && now < new Date(year + 1, 1, 1);
  return active ? recap : { ...recap, story: null };
}

export const queries = {
  listeningStats: () =>
    queryOptions({
      queryKey: ["listeningStats"],
      queryFn: api.listeningStats,
      ...onReturn,
      refetchInterval: BACKGROUND_REFRESH_MS,
    }),
  libraryOrder: () =>
    queryOptions({ queryKey: ["libraryOrder"], queryFn: api.libraryOrder, ...onReturn }),
  libraryFolders: () =>
    queryOptions({
      queryKey: ["libraryFolders"],
      queryFn: () => api.libraryFolders(),
      ...onReturn,
    }),
  savedLibrary: () =>
    queryOptions({
      queryKey: ["savedLibrary"],
      queryFn: () => api.savedLibrary(),
      ...onReturn,
    }),
  config: () =>
    queryOptions({ queryKey: ["config"], queryFn: () => api.config(), staleTime: Infinity }),

  settings: settingsOptions,

  sessions: () => queryOptions({ queryKey: ["sessions"], queryFn: () => api.sessions() }),
  signIns: () => queryOptions({ queryKey: ["signIns"], queryFn: () => api.signIns() }),
  invitations: () => queryOptions({ queryKey: ["invitations"], queryFn: () => api.invitations() }),

  tasteRules: () => queryOptions({ queryKey: ["tasteRules"], queryFn: () => api.tasteRules() }),

  yearRecap: () =>
    queryOptions({
      queryKey: ["yearRecap"],
      queryFn: async ({ client, signal }): Promise<YearRecap> => {
        const recap = await loadYearRecap(signal);
        signal.throwIfAborted();
        if (!isDesktop && typeof navigator !== "undefined" && !navigator.onLine) return recap;
        if (recap.story) void cachePageShell("/year");
        for (const mix of recap.playlists) {
          void cachePageShell(`/playlists/${mix.id}`);
          void client.prefetchQuery({ ...queries.playlist(mix.id), meta: { handlesError: true } });
        }
        return recap;
      },
      meta: { hasOfflineFallback: true },
      refetchOnReconnect: "always",
      retry: false,
      staleTime: 600_000,
    }),

  recap: () =>
    queryOptions({
      queryKey: ["recap"],
      queryFn: () => api.recap(),
      retry: false,
      staleTime: 3_600_000,
    }),

  homeFeed: () =>
    queryOptions({ queryKey: ["homeFeed"], queryFn: ({ signal }) => api.homeFeed(signal) }),

  waveform: (trackId: string, mediaVersion?: string) =>
    queryOptions({
      queryKey: ["waveform", trackId, WAVEFORM_VERSION, mediaVersion],
      queryFn: async () => {
        try {
          const waveform = await api.waveform(trackId, mediaVersion);
          return waveform.version === WAVEFORM_VERSION && waveform.peaks.length > 0
            ? waveform.peaks
            : null;
        } catch (error) {
          if (error instanceof ApiError && error.status === 404) return null;
          throw error;
        }
      },
      staleTime: (query) => (query.state.data ? Infinity : 0),
      refetchOnWindowFocus: true,
      refetchInterval: ({ state }) => (state.data === null ? metadataRetry(state) : false),
      retry: false,
    }),

  lyrics: (trackId: string) =>
    queryOptions({
      queryKey: ["lyrics", trackId],
      queryFn: async () => (await api.lyrics(trackId)) ?? null,
      staleTime: 60_000,
      refetchOnWindowFocus: true,
      refetchInterval: (query) => {
        const lyrics = query.state.data;
        if (
          lyrics?.source === "Manual" ||
          (lyrics?.lines.length &&
            lyrics.lines.every((line) => !line.text.trim() || line.words?.length))
        )
          return false;
        return metadataRetry(query.state);
      },
    }),

  homeMix: (kind: HomeMixSlug) =>
    queryOptions({
      queryKey: ["homeMix", kind],
      queryFn: ({ signal }) => api.homeMix(kind, signal),
    }),

  tracks: (params: TrackListParams) =>
    queryOptions({
      queryKey: ["tracks", params],
      ...(params.q ? { gcTime: SEARCH_GC_MS } : {}),
      queryFn: ({ signal }) => api.tracks(params, signal),
      placeholderData: (previous, query) =>
        canKeepCatalogPage(query?.queryKey, params.q) ? previous : undefined,
    }),

  albums: (
    params: PageParams & {
      artistId?: string;
      recentFirst?: boolean;
      sort?: "title" | "recent" | "release";
      direction?: SortDirection;
      q?: string;
    },
  ) =>
    queryOptions({
      queryKey: ["albums", params],
      queryFn: ({ signal }) => api.albums(params, signal),
      placeholderData: (previous, query) =>
        canKeepCatalogPage(query?.queryKey, params.q) ? previous : undefined,
    }),

  album: (id: string) =>
    queryOptions({
      queryKey: ["album", id],
      gcTime: DETAIL_GC_MS,
      queryFn: ({ signal }) => api.album(id, signal),
    }),

  albumsFeed: ({
    recentFirst = false,
    sort,
    direction,
    q,
  }: {
    recentFirst?: boolean;
    sort?: "title" | "recent" | "release";
    direction?: SortDirection;
    q?: string;
  } = {}) =>
    infiniteQueryOptions({
      queryKey: ["albums", "feed", { recentFirst, sort, direction, q }],
      ...(q ? { gcTime: SEARCH_GC_MS } : {}),
      queryFn: ({ pageParam, signal }) =>
        api.albums(
          {
            page: pageParam,
            pageSize: CARD_PAGE_SIZE,
            recentFirst,
            ...(sort ? { sort } : {}),
            ...(direction ? { direction } : {}),
            q,
          },
          signal,
        ),
      initialPageParam: 1,
      getNextPageParam: (last) => (last.page < last.totalPages ? last.page + 1 : undefined),
      placeholderData: (previous, query) =>
        canKeepCatalogPage(query?.queryKey, q) ? previous : undefined,
    }),

  artistsFeed: ({ q }: { q?: string } = {}) =>
    infiniteQueryOptions({
      queryKey: ["artists", "feed", { q }],
      ...(q ? { gcTime: SEARCH_GC_MS } : {}),
      queryFn: ({ pageParam, signal }) =>
        api.artists({ page: pageParam, pageSize: CARD_PAGE_SIZE, q }, signal),
      initialPageParam: 1,
      getNextPageParam: (last) => (last.page < last.totalPages ? last.page + 1 : undefined),
      placeholderData: (previous, query) =>
        canKeepCatalogPage(query?.queryKey, q) ? previous : undefined,
    }),

  artist: (id: string, page = 1) =>
    queryOptions({
      queryKey: ["artist", id, page],
      gcTime: DETAIL_GC_MS,
      queryFn: ({ signal }) => api.artist(id, { page, pageSize: TRACK_PAGE_SIZE }, signal),
      placeholderData: keepPreviousOf<ArtistDetail>(id),
    }),

  genres: () => queryOptions({ queryKey: ["genres"], queryFn: ({ signal }) => api.genres(signal) }),

  genreTracks: (id: string | null, params: PageParams) =>
    queryOptions({
      queryKey: ["genreTracks", id, params],
      queryFn: ({ signal }) => api.genreTracks(id!, params, signal),
      enabled: id !== null,
      placeholderData: keepPreviousOf<Paged<Track>>(id),
    }),

  search: (q: string) =>
    queryOptions({
      queryKey: ["search", q],
      queryFn: ({ signal }) => api.search(q, 25, signal),
      gcTime: SEARCH_GC_MS,
      enabled: isSearchable(q),
      meta: { handlesError: true },
    }),

  searchPopular: () =>
    queryOptions({
      queryKey: popularSearchKey,
      queryFn: ({ signal }) => api.searchPopular(signal),
    }),

  searchTab: <T extends SearchTab>(tab: T, q: string, params: PageParams) =>
    queryOptions({
      queryKey: ["search", tab, q, params],
      queryFn: ({ signal }) => api.searchTab(tab, q, params, signal),
      gcTime: SEARCH_GC_MS,
      enabled: isSearchable(q),
      placeholderData: (previous, query) =>
        query?.queryKey[1] === tab && query.queryKey[2] === q ? previous : undefined,
    }),

  favorites: (params: PageParams) =>
    queryOptions({
      queryKey: ["favorites", params],
      queryFn: () => api.favorites(params),
      placeholderData: keepPreviousData,
    }),

  playlists: () => queryOptions({ queryKey: ["playlists"], queryFn: () => api.playlists() }),

  libraryOverview: () =>
    queryOptions({ queryKey: ["libraryOverview"], queryFn: () => api.libraryOverview() }),

  libraryMap: (projection: MapProjection = "2d") =>
    queryOptions({
      queryKey: projection === "3d" ? ["libraryMap", "3d"] : ["libraryMap"],
      queryFn: ({ signal }) => api.libraryMap(projection, signal),
      staleTime: 300_000,
      refetchInterval: (query) => {
        const data = query.state.data;
        if (!data || data.deferredReason) return false;
        if (!data.updating && data.totalTracks === 0) return false;
        if (data.updating && data.points.length === 0) return 2_000;
        if (data.updating || data.points.length === 0) return 15_000;
        return data.points.length < data.totalTracks ? 60_000 : false;
      },
    }),

  duplicates: () => queryOptions({ queryKey: ["duplicates"], queryFn: () => api.duplicates() }),

  libraryScan: () =>
    queryOptions({
      queryKey: ["libraryScan"],
      queryFn: () => api.libraryScan(),
      refetchInterval: (query) => (query.state.data?.running ? 2000 : false),
    }),

  publicPlaylists: () =>
    queryOptions({ queryKey: ["playlists", "public"], queryFn: () => api.publicPlaylists() }),

  playlist: (id: string) =>
    queryOptions({
      queryKey: ["playlist", id],
      gcTime: DETAIL_GC_MS,
      queryFn: ({ signal }) => api.playlist(id, signal),
    }),

  playlistMemberships: (trackId: string) =>
    queryOptions({
      queryKey: ["playlistMemberships", trackId],
      queryFn: ({ signal }) => api.playlistMemberships(trackId, signal),
    }),

  playlistSuggestions: (id: string) =>
    queryOptions({
      queryKey: ["playlistSuggestions", id],
      queryFn: ({ signal }) => api.playlistSuggestions(id, signal),
    }),

  recentlyPlayed: (params: PageParams) =>
    queryOptions({
      queryKey: ["history", "recent", params],
      queryFn: () => api.recentlyPlayed(params),
      placeholderData: keepPreviousData,
    }),

  history: (params: PageParams) =>
    queryOptions({
      queryKey: ["history", "log", params],
      queryFn: () => api.history(params),
      placeholderData: keepPreviousData,
    }),

  adminUsers: (params: PageParams) =>
    queryOptions({
      queryKey: ["adminUsers", params],
      queryFn: () => api.adminUsers(params),
      placeholderData: keepPreviousData,
    }),
};

export function prefetchSearchCategory(client: QueryClient, tab: CatalogTab, q?: string) {
  switch (tab) {
    // The audiobook provider already loads the catalog and its local copy.
    case "audiobooks":
      return Promise.resolve();
    case "tracks":
      return client.prefetchQuery(
        queries.tracks({ page: 1, pageSize: TRACK_PAGE_SIZE, sort: "Title", direction: "asc", q }),
      );
    case "albums":
      return client.prefetchInfiniteQuery(queries.albumsFeed({ q }));
    case "artists":
      return client.prefetchInfiniteQuery(queries.artistsFeed({ q }));
    case "genres":
      return client.prefetchQuery(queries.genres());
    case "playlists":
      return client.prefetchQuery(queries.playlists());
  }
}

export const navigationPrefetch: Record<string, (client: QueryClient) => Promise<void>> = {
  "/": (client) => client.prefetchQuery(queries.homeFeed()),
  "/library": async (client) => {
    await Promise.all([
      client.prefetchQuery(queries.savedLibrary()),
      client.prefetchQuery(queries.libraryFolders()),
      client.prefetchQuery(queries.libraryOrder()),
      client.prefetchQuery(queries.favorites({ page: 1, pageSize: 1 })),
    ]);
  },
  "/search": (client) => client.prefetchQuery(queries.genres()),
  "/favorites": (client) =>
    client.prefetchQuery(queries.favorites({ page: 1, pageSize: TRACK_PAGE_SIZE })),
  "/recently-played": (client) =>
    client.prefetchQuery(queries.recentlyPlayed({ page: 1, pageSize: TRACK_PAGE_SIZE })),
};

export async function prefetchRouteData(
  client: QueryClient,
  href: string,
  trackCount?: number,
): Promise<void> {
  const path = href.split(/[?#]/)[0];
  if (path === "/search") {
    const params = new URLSearchParams(href.split("?")[1]?.split("#")[0]);
    const tab = params.get("tab");
    if (isCatalogTab(tab))
      return prefetchSearchCategory(client, tab, params.get("q")?.trim() || undefined);
  }
  if (navigationPrefetch[path]) return navigationPrefetch[path](client);
  const detail = /^\/(albums|artists|playlists)\/([^/]+)$/.exec(path);
  if (!detail) return;
  const [, kind, id] = detail;
  // Artist tracks are paginated. Album and playlist details contain the entire list.
  if (kind !== "artists" && (trackCount == null || trackCount > MAX_PREFETCH_TRACKS)) return;
  if (kind === "albums") await client.prefetchQuery(queries.album(id));
  else if (kind === "playlists") await client.prefetchQuery(queries.playlist(id));
  else await client.prefetchQuery(queries.artist(id));
}

const invalidates = {
  library: [
    ["libraryOrder"],
    ["libraryFolders"],
    ["savedLibrary"],
    ["tracks"],
    ["albums"],
    ["album"],
    ["artists"],
    ["artist"],
    ["genres"],
    ["genreTracks"],
    ["search"],
    ["homeFeed"],
    ["homeMix"],
    ["libraryOverview"],
    ["libraryMap"],
    ["duplicates"],
  ],
  playlists: [
    ["savedLibrary"],
    ["playlists"],
    ["playlist"],
    ["playlistMemberships"],
    ["playlistSuggestions"],
    ["homeFeed"],
  ],
  favorites: [
    ["favorites"],
    ["tracks"],
    ["album"],
    ["artist"],
    ["playlist"],
    ["genreTracks"],
    ["search"],
    ["history"],
    ["duplicates"],
    ["yearRecap"],
    ["recap"],
    ["homeFeed"],
    ["homeMix"],
    ["libraryOverview"],
  ],
  history: [["history"], ["listeningStats"], ["homeFeed"], ["homeMix"], popularSearchKey],
  recommendations: [["tasteRules"], ["homeFeed"], ["homeMix"]],
} as const;

export type InvalidationScope = keyof typeof invalidates;

export function invalidateScopes(client: QueryClient, scopes: InvalidationScope[]) {
  const keys = scopes.flatMap((scope) => [...invalidates[scope]]);
  return client.invalidateQueries({
    predicate: (query) => keys.some((queryKey) => matchQuery({ queryKey }, query)),
  });
}
