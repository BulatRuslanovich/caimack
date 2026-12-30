// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useMemo, useSyncExternalStore } from "react";
import type { Track, User } from "@/lib/types";
import { isDesktop } from "./runtime";

export { isDesktop } from "./runtime";

export type Transfer = {
  track: Track;
  status: "queued" | "running" | "failed" | "complete";
  bytes: number;
  total: number | null;
  error?: string | null;
};

type LocalAudio = { source: "original" | "hls"; version?: string };

export type DesktopStatus = {
  server: string | null;
  allowHttp: boolean;
  user: User | null;
  online: boolean;
  keepInTray: boolean;
  downloads: Transfer[];
  revision: string;
  localTracks: Record<string, LocalAudio & { alternate?: LocalAudio }>;
  autoDownloads: boolean;
  sync: {
    folder: string | null;
    remote: boolean;
    manual: boolean;
    phase:
      | "checking"
      | "sending"
      | "files"
      | "waiting"
      | "paused"
      | "login"
      | "ready"
      | "error"
      | "confirm";
    checkedAt: string | null;
    unfinished: number;
    confirmation?: { count: number; bytes: number; free: number } | null;
    enabled: boolean;
    paused: boolean;
    running: boolean;
    completed: number;
    total: number;
    bytes: number;
    trackBytes: number;
    size: number;
    lastAt: string | null;
    error: string | null;
    pending: number;
    rejected: { id: string; message: string }[];
  };
};

export async function desktopRequest<T>(path: string, body?: unknown, method = "POST"): Promise<T> {
  const response = await fetch(
    "/desktop" + path,
    body === undefined
      ? undefined
      : {
          method,
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(body),
        },
  );
  if (!response.ok) {
    const error = (await response.json().catch(() => null)) as { detail?: string } | null;
    throw new Error(error?.detail ?? response.statusText);
  }
  return response.json() as Promise<T>;
}

let status: DesktopStatus | null = null;
type StatusUpdate = Omit<DesktopStatus, "downloads" | "localTracks"> &
  Partial<Pick<DesktopStatus, "downloads" | "localTracks">> & {
    progress: { id: string; bytes: number; total: number | null }[];
  };
let serialized = "";
let started = false;
let transferring = false;
let timer: ReturnType<typeof setTimeout> | null = null;
let pending: Promise<DesktopStatus> | null = null;
const listeners = new Set<() => void>();

export function refreshDesktop(): Promise<DesktopStatus> {
  pending ??= desktopRequest<StatusUpdate>(
    status?.revision ? "/status?revision=" + encodeURIComponent(status.revision) : "/status",
  )
    .then(({ downloads, localTracks, progress, revision: nextRevision, ...info }) => {
      const json = JSON.stringify([nextRevision, progress, info]);
      if (status && json === serialized) return status;
      const transfers = downloads ?? status?.downloads ?? [];
      const next: DesktopStatus = {
        ...info,
        revision: nextRevision,
        localTracks: localTracks ?? status?.localTracks ?? {},
        downloads: progress.length
          ? transfers.map((item) => {
              if (item.status !== "running") return item;
              const current = progress.find((value) => value.id === item.track.id);
              return current ? { ...item, bytes: current.bytes, total: current.total } : item;
            })
          : transfers,
      };
      transferring = progress.length > 0 || info.sync.running;
      const reconnected = status && !status.online && next.online;
      const synced = status && next.sync.lastAt && status.sync.lastAt !== next.sync.lastAt;
      const signedOut = status?.user && !next.user;
      status = next;
      serialized = json;
      listeners.forEach((listener) => listener());
      if (reconnected || synced) window.dispatchEvent(new Event("caimack:refetch"));
      if (signedOut && location.pathname !== "/login")
        window.dispatchEvent(new Event("caimack:signed-out"));
      return next;
    })
    .finally(() => {
      pending = null;
      if (started) {
        if (timer !== null) clearTimeout(timer);
        timer = setTimeout(poll, transferring ? 1200 : 10000);
      }
    });
  return pending;
}

function poll() {
  void refreshDesktop().catch(() => {});
}

export function startDesktopStatus() {
  if (started) return;
  started = true;
  window.addEventListener("caimack:resume", poll);
  window.addEventListener("focus", poll);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) poll();
  });
  poll();
}

function subscribe(listener: () => void) {
  if (!isDesktop) return () => {};
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function useDesktopStatus() {
  return useSyncExternalStore(
    subscribe,
    () => status,
    () => null,
  );
}

export function useDesktopDownloaded(id: string) {
  return useSyncExternalStore(
    subscribe,
    () => !status?.sync.enabled && !!status?.localTracks[id],
    () => false,
  );
}

export function useDesktopOffline() {
  return useSyncExternalStore(
    subscribe,
    () => status?.online === false,
    () => false,
  );
}

export function useDesktopOfflinePlayback() {
  const check = () => Boolean(status && (!status.online || status.sync.enabled));
  return useSyncExternalStore(subscribe, check, () => false);
}

export function useDesktopUnavailable(id: string) {
  const check = () => !canPlayLocally(id);
  return useSyncExternalStore(subscribe, check, () => false);
}

export function usePlayableTracks(tracks: Track[]) {
  const local = useSyncExternalStore(
    subscribe,
    () => (status?.online === false ? status.localTracks : null),
    () => null,
  );
  return useMemo(
    () => (local ? tracks.filter((track) => local[track.id]) : tracks),
    [tracks, local],
  );
}

export function canPlayLocally(id: string) {
  return !isDesktop || !status || status.online || !!status.localTracks[id];
}

export function availableSource(
  status: Pick<DesktopStatus, "localTracks" | "online">,
  id: string,
  mediaVersion?: string,
) {
  const local = status.localTracks[id];
  if (status.online && mediaVersion && local?.version !== mediaVersion)
    return local?.alternate?.version === mediaVersion ? local.alternate.source : undefined;
  return local?.source;
}

export function localSource(id: string, mediaVersion?: string) {
  if (!isDesktop || !status) return undefined;
  return availableSource(status, id, mediaVersion);
}
