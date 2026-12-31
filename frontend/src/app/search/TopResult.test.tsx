// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import type { Track } from "@/lib/types";
import { TopResult } from "./TopResult";

const nowPlaying = vi.hoisted(() => ({ currentTrackId: "match", isPlaying: true }));
const track = { id: "match", title: "House of Cards", artistName: "Machine Girl" } as Track;

vi.mock("@/contexts/I18nContext", () => ({ useT: () => (key: string) => key }));
vi.mock("@/contexts/PlayerContext", () => ({
  useNowPlaying: () => nowPlaying,
  usePlayerActions: () => ({}),
}));

it.each([
  { currentTrackId: track.id, isPlaying: true, label: "action.pause" },
  { currentTrackId: track.id, isPlaying: false, label: "action.playNamed" },
  { currentTrackId: "next", isPlaying: true, label: "action.playNamed" },
])("shows $label for a track match", ({ label, ...state }) => {
  Object.assign(nowPlaying, state);

  const markup = renderToStaticMarkup(
    <QueryClientProvider client={new QueryClient()}>
      <TopResult top={{ kind: "Track", track }} />
    </QueryClientProvider>,
  );

  expect(markup).toContain(`aria-label="${label}"`);
});

it.each([true, false])("offers favorite and track actions on a match (liked: %s)", (isFavorite) => {
  const markup = renderToStaticMarkup(
    <QueryClientProvider client={new QueryClient()}>
      <TopResult top={{ kind: "Track", track: { ...track, isFavorite } }} compactTrack />
    </QueryClientProvider>,
  );
  expect(markup).toContain(`aria-pressed="${isFavorite}"`);
  expect(markup).toContain(isFavorite ? "tracks.removeFromFavorites" : "tracks.addToFavorites");
  expect(markup).toContain('aria-label="tracks.moreActions"');
  expect(markup).toContain('aria-haspopup="menu"');
});
