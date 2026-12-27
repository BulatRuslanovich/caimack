// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { queries } from "@/lib/queries";
import type { Track } from "@/lib/types";
import { ArtistPage } from "./ArtistPage";

const view = vi.hoisted(() => ({ page: 1, playQueue: vi.fn(), click: vi.fn() }));
vi.mock("next/navigation", () => ({ useParams: () => ({ id: "artist" }) }));
vi.mock("@/lib/usePage", () => ({ usePage: () => [view.page, vi.fn()] }));
vi.mock("@/contexts/AuthContext", () => ({ useAuth: () => ({ isAdmin: false }) }));
vi.mock("@/contexts/I18nContext", () => ({ useT: () => (key: string) => key }));
vi.mock("@/components/DetailHeader", () => ({
  DetailHeader: ({ actions }: { actions: ReactNode }) => actions,
}));
vi.mock("@/contexts/PlayerContext", () => ({
  useNowPlaying: () => ({ currentTrackId: null, isPlaying: false }),
  useQueueView: () => ({ queue: [], radioSession: null }),
  usePlayerActions: () => ({ playQueue: view.playQueue }),
}));
vi.mock("@/components/ui/button", () => ({
  Button: ({ onClick }: { onClick: () => void }) => {
    view.click.mockImplementation(onClick);
    return null;
  },
}));
vi.mock("@/components/ShuffleButton", () => ({ ShuffleButton: () => null }));
vi.mock("@/components/RadioButton", () => ({ RadioButton: () => null }));
vi.mock("@/components/PageToolbar", () => ({ Pagination: () => null }));
vi.mock("@/components/collection/RankedList", () => ({
  RankedList: ({ tracks }: { tracks: Track[] }) => <ol>{tracks[0].id}</ol>,
}));
vi.mock("@/components/TrackList", () => ({
  TrackList: ({ tracks }: { tracks: Track[] }) => <ul>{tracks[0].id}</ul>,
}));

it.each([1, 2])("keeps Play aligned with Popular while browsing page %i", (page) => {
  view.page = page;
  view.playQueue.mockClear();
  view.click.mockReset();
  const client = new QueryClient();
  for (const number of [1, 2]) {
    const items = Array.from({ length: 50 }, (_, i) => ({
      id: `song-${number}-${i}`,
      title: `Song ${i}`,
      artistId: "artist",
      artistName: "Artist",
      durationSeconds: 180,
      originalFileName: `${number}-${i}.mp3`,
      isFavorite: false,
      hasCover: false,
      hasLyrics: false,
      createdAt: "2026-01-01T00:00:00Z",
    }));
    client.setQueryData(queries.artist("artist", number).queryKey, {
      id: "artist",
      name: "Artist",
      hasImage: false,
      genres: [],
      albums: [],
      tracks: { items, total: 100, page: number, pageSize: 50, totalPages: 2 },
    });
  }
  const markup = renderToStaticMarkup(
    <QueryClientProvider client={client}>
      <ArtistPage />
    </QueryClientProvider>,
  );
  view.click();
  expect(view.playQueue).toHaveBeenCalledWith(
    client.getQueryData(queries.artist("artist").queryKey)?.tracks.items,
    0,
  );
  expect(markup).toContain("<ol>song-1-0</ol>");
  expect(markup).toContain(`<ul>song-${page}-0</ul>`);
  client.clear();
});
