// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { storedSetting } from "@/lib/storage";
import { musicApi } from "./music";
import { useAvailableIntegrations } from "./registry";
import { VK_CONNECTION_QUERY, vkMusicConnection, type VkMusicConnection } from "./vk/vkMusic";
import { useHasYandexToken } from "./yandex/useYandexMusic";

const disabledSourcesSetting = storedSetting("caimack.musicSources.disabled");
const externalSearch = storedSetting("caimack.musicSources.externalSearch");
const playlistImport = storedSetting("caimack.musicSources.playlistImport");

function disabledSources(value: string | null): string[] {
  try {
    const sources: unknown = JSON.parse(value ?? "[]");
    return Array.isArray(sources)
      ? sources.filter((source): source is string => typeof source === "string")
      : [];
  } catch {
    return [];
  }
}

export function useMusicDefaults() {
  const value = useSyncExternalStore(
    disabledSourcesSetting.subscribe,
    disabledSourcesSetting.read,
    () => null,
  );
  return disabledSources(value);
}

export function setMusicDefault(id: string, enabled: boolean) {
  const disabled = new Set(disabledSources(disabledSourcesSetting.read()));
  if (enabled) disabled.delete(id);
  else disabled.add(id);
  disabledSourcesSetting.write(disabled.size ? JSON.stringify([...disabled]) : null);
}

export function useExternalMusicSearch() {
  return useSyncExternalStore(
    externalSearch.subscribe,
    () => externalSearch.read() !== "off",
    () => false,
  );
}

export function setExternalMusicSearch(enabled: boolean) {
  externalSearch.write(enabled ? null : "off");
}

export function usePlaylistLinkImport() {
  return useSyncExternalStore<boolean | null>(
    playlistImport.subscribe,
    () => playlistImport.read() !== "off",
    () => null,
  );
}

export function setPlaylistLinkImport(enabled: boolean) {
  playlistImport.write(enabled ? null : "off");
}

export function useMusicSources(enabled: boolean) {
  const native = useAvailableIntegrations();
  const hasToken = useHasYandexToken();
  const { data: vk } = useQuery<VkMusicConnection>({
    queryKey: VK_CONNECTION_QUERY,
    queryFn: vkMusicConnection,
    enabled: false,
  });
  const catalog = useQuery({
    queryKey: ["music-sources", hasToken],
    queryFn: ({ signal }) => musicApi.sources(signal),
    enabled,
    placeholderData: keepPreviousData,
    staleTime: 10_000,
    meta: { handlesError: true },
  });
  const sources = (catalog.data ?? []).flatMap((source) => {
    if (source.id === "vk" || source.id === "yandex") {
      if (!native.some(({ id }) => id === source.id)) return [];
      if (source.id === "vk" && vk !== "ready") {
        return [
          { ...source, status: "needsBrowser" as const, audioStatus: "needsBrowser" as const },
        ];
      }
      if (source.id === "yandex" && !hasToken) {
        return [{ ...source, status: "needsToken" as const, audioStatus: "needsToken" as const }];
      }
    }
    return [source];
  });
  return { sources, catalog, vk };
}
