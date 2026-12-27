// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { ru } from "@/lib/i18n/ru";
import { queries } from "@/lib/queries";
import type { YearRecap } from "@/lib/types";
import { YearBanner } from "./YearBanner";

function banner(data: YearRecap) {
  const client = new QueryClient();
  client.setQueryData(queries.yearRecap().queryKey, data);
  return renderToStaticMarkup(
    <QueryClientProvider client={client}>
      <I18nProvider initialLocale="ru" initialDictionary={ru}>
        <YearBanner />
      </I18nProvider>
    </QueryClientProvider>,
  );
}

it("keeps every annual mix reachable outside story season without a library query", () => {
  const markup = banner({
    story: null,
    playlists: [
      { id: "latest", year: 2026, hasCover: true, trackCount: 100 },
      { id: "earlier", year: 2025, hasCover: true, trackCount: 12 },
    ],
  });
  expect(markup).toContain('href="/playlists/latest"');
  expect(markup).toContain('href="/playlists/earlier"');
  expect(markup).toContain("Мой топ 2026");
  expect(markup).toContain("12 треков");
  expect(markup).not.toContain('href="/year"');
});

it("omits the banner if there is neither listening history nor an annual mix", () => {
  expect(banner({ story: null, playlists: [] })).toBe("");
});
