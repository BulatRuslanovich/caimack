// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useState } from "react";
import type { CatalogTab } from "@/lib/searchNavigation";
import { useAuth } from "@/contexts/AuthContext";
import { isMusicLink, type MusicSearchKind, type MusicSource } from "@/integrations/music";
import {
  useExternalMusicSearch,
  useMusicDefaults,
  useMusicSources,
  usePlaylistLinkImport,
} from "@/integrations/useMusicSources";

export interface ImportReview {
  job: string;
  position: number;
  title: string;
  origin: string;
}

export function musicSearchMode(
  query: string,
  tab: CatalogTab | null,
  options: {
    isAdmin: boolean;
    externalSearch: boolean;
    linkImport: boolean | null;
    reviewing?: boolean;
    filterOpen?: boolean;
  },
) {
  const musicLink = options.isAdmin && isMusicLink(query);
  const playlistLink = musicLink && options.linkImport === true;
  const workspace =
    options.isAdmin && (musicLink || tab === null || tab === "tracks" || tab === "albums");
  const search = options.externalSearch || (options.linkImport === true && !!options.reviewing);
  const unified = playlistLink || (workspace && !musicLink && search);
  const length = Array.from(query).length;
  const validTerm = length >= 2 && length <= 200;
  const loadSources = unified && (playlistLink || validTerm || !!options.filterOpen);
  return { musicLink, playlistLink, workspace, unified, validTerm, loadSources };
}

export function searchSources(
  sources: MusicSource[],
  disabled: string[],
  filters: Record<string, boolean>,
  tab: CatalogTab | null,
  playlistLink: boolean,
) {
  // Settings limit the catalog. Only the remaining services can be toggled for this search.
  const available = sources.filter(({ id }) => !disabled.includes(id));
  const searchable = available.filter(({ capabilities }) =>
    tab === "albums" && !playlistLink
      ? capabilities.albums
      : tab === "tracks" || playlistLink
        ? capabilities.tracks
        : capabilities.tracks || capabilities.albums,
  );
  const enabled = (id: string) => !disabled.includes(id) && filters[id] !== false;
  const selected = searchable.filter(({ id, status }) => status === "ready" && enabled(id));
  return { available, searchable, enabled, selected };
}

export function useMusicSearch(query: string, tab: CatalogTab | null) {
  const [review, setReview] = useState<ImportReview>();
  const { isAdmin } = useAuth();
  const externalSearch = useExternalMusicSearch();
  const linkImport = usePlaylistLinkImport();
  const disabledSources = useMusicDefaults();
  const [filters, setFilters] = useState<Record<string, boolean>>({});

  const [filterOpen, setFilterOpen] = useState(false);
  const { musicLink, playlistLink, unified, workspace, validTerm, loadSources } = musicSearchMode(
    query,
    tab,
    { isAdmin, externalSearch, linkImport, reviewing: !!review, filterOpen },
  );
  const { sources, catalog, vk } = useMusicSources(loadSources);
  const { available, searchable, enabled, selected } = searchSources(
    sources,
    disabledSources,
    filters,
    tab,
    playlistLink,
  );
  const kind: MusicSearchKind = tab === "albums" ? "albums" : tab === "tracks" ? "tracks" : "all";
  return {
    musicLink,
    playlistLink,
    linkImport,
    unified,
    workspace,
    filter: {
      sources: searchable,
      vkStatus: vk,
      enabled,
      count: selected.length,
      loading: catalog.isPending,
      failed: catalog.isError,
      onOpenChange: setFilterOpen,
      onToggle: (id: string) => setFilters((current) => ({ ...current, [id]: !enabled(id) })),
    },
    search: {
      review,
      setReview,
      validTerm,
      linkImportEnabled: linkImport === true,
      selection: selected.map(({ id }) => id),
      sources: available,
      kind,
      link: playlistLink,
    },
  };
}
