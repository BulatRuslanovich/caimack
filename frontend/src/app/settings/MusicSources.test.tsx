// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import type { MusicImport } from "@/integrations/music";
import { MusicSources } from "./MusicSources";

vi.mock("@/integrations/registry", () => ({ useAvailableIntegrations: () => [] }));

it("shows a waiting import and its saved progress after leaving search", () => {
  const client = new QueryClient();
  client.setQueryData<MusicImport[]>(
    ["music-imports"],
    [
      {
        id: "paused",
        state: "waiting",
        title: "My collection",
        total: 17,
        done: 5,
        failed: 0,
        error: null,
        partial: false,
        omitted: 0,
        playlistId: null,
      },
    ],
  );
  const markup = renderToStaticMarkup(
    <QueryClientProvider client={client}>
      <I18nProvider initialLocale="en" initialDictionary={en}>
        <MusicSources />
      </I18nProvider>
    </QueryClientProvider>,
  );
  expect(markup).toContain(en["music.importHistory"]);
  expect(markup).toContain("My collection");
  expect(markup).toContain(en["music.state.waiting"]);
  expect(markup).toContain("5/17");
});
