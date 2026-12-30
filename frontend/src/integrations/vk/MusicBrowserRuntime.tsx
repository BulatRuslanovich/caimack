// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useCallback, useEffect, useSyncExternalStore } from "react";
import { request } from "@/lib/http";
import { useQuery, useQueryClient, type QueryCache } from "@tanstack/react-query";
import { activeImport, importsQuery, type MusicImport } from "../music";
import {
  getVkPlaylist,
  searchVkMusic,
  fetchVkAudio,
  VkMusicError,
  vkMusicConnection,
  VK_CONNECTION_QUERY,
  type VkMusicConnection,
} from "./vkMusic";

type Ticket = { id: string } & (
  | { action: "search"; query: string }
  | { action: "playlist"; source: string }
  | { action: "download"; query: string; trackId: string }
  | { action: "playlistTrack"; source: string; trackId: string }
);

async function answer(ticket: Ticket) {
  switch (ticket.action) {
    case "search":
      return searchVkMusic(ticket.query);
    case "playlist":
      return getVkPlaylist(ticket.source);
    case "download":
      return fetchVkAudio({ query: ticket.query, trackId: ticket.trackId });
    case "playlistTrack":
      return fetchVkAudio({ source: ticket.source, trackId: ticket.trackId });
  }
}

export function browserWork(jobs: Pick<MusicImport, "usesBrowser" | "state">[] | undefined) {
  return jobs?.some((job) => job.usesBrowser && activeImport(job)) ?? false;
}

export function sourcesOpen(cache: QueryCache) {
  return !!cache.find({ queryKey: ["music-sources"], exact: false, type: "active" });
}

export function MusicBrowserRuntime() {
  const client = useQueryClient();
  const cache = client.getQueryCache();
  const open = useSyncExternalStore(
    useCallback(
      (notify) =>
        cache.subscribe(({ query }) => {
          if (query.queryKey[0] === "music-sources") notify();
        }),
      [cache],
    ),
    () => sourcesOpen(cache),
    () => false,
  );
  // Recover background work on opening the sources, then follow only jobs
  // which still need this browser when the user leaves the screen.
  const jobs = useQuery({
    ...importsQuery,
    enabled: ({ state }) => (open ? state.status === "pending" : browserWork(state.data)),
    refetchInterval: 10_000,
    refetchIntervalInBackground: true,
  });
  const needed = open || browserWork(jobs.data);

  useEffect(() => {
    if (!needed) return;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number | undefined;
    let status: VkMusicConnection | undefined;
    let nextProbe = 0;
    let connected = false;

    async function poll() {
      try {
        if (Date.now() >= nextProbe) {
          status = await vkMusicConnection();
          if (signal.aborted) return;
          client.setQueryData(VK_CONNECTION_QUERY, status);
          nextProbe = Date.now() + 5_000;
        }
        if (status !== "ready") {
          connected = false;
          return;
        }
        const ticket = await request<Ticket | null>("/music/browser", { signal });
        if (!connected && !signal.aborted) {
          connected = true;
          void client.invalidateQueries({ queryKey: ["music-sources"] });
        }
        if (!ticket || signal.aborted) return;
        const reply = await answer(ticket)
          .then((value) => ({ value }))
          .catch((error: unknown) => ({
            error: error instanceof VkMusicError ? error.code : "unavailable",
          }));
        if (!signal.aborted) {
          await request<void>(`/music/browser/${ticket.id}`, {
            signal,
            method: "POST",
            body: reply,
          });
        }
      } catch {
        connected = false;
        // The server may have discarded a request after the query was cancelled.
      } finally {
        if (!signal.aborted) timer = window.setTimeout(poll, status === "ready" ? 1250 : 5000);
      }
    }

    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [needed, client]);

  return null;
}
