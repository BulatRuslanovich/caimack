// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import { queries } from "@/lib/queries";
import type { ExactRadioStats, RecommendationStats as Stats } from "@/lib/types";
import { RecommendationStats } from "./RecommendationStats";

const empty: Stats = { days: 30, exactRadio: [] };

function render(stats: Stats) {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity } } });
  client.setQueryData(queries.recommendationStats(30).queryKey, stats);
  client.setQueryData(queries.tasteRules().queryKey, []);
  return renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <QueryClientProvider client={client}>
        <RecommendationStats />
      </QueryClientProvider>
    </I18nProvider>,
  );
}

const exact: ExactRadioStats = {
  mode: "personal",
  client: "web",
  position: 1,
  policyVersion: 2,
  modelVersion: null,
  offered: 8,
  queued: 0,
  started: 0,
  measured: 0,
  finished: 0,
  earlySkips: 0,
  unplayed: 0,
  pending: 8,
  listenedSeconds: 0,
};

describe("recommendation report", () => {
  it("keeps taste controls available while statistics are collected", () => {
    const html = render(empty);
    expect(html).toContain("Collecting statistics");
    expect(html).toContain("Find something to play");
    expect(html).toContain("Nothing excluded");
    expect(html).not.toContain("My radio");
  });

  it("shows queue and outcome rates by mode and response position", () => {
    const html = render({
      ...empty,
      exactRadio: [
        {
          ...exact,
          offered: 120,
          queued: 110,
          started: 100,
          measured: 10,
          finished: 6,
          earlySkips: 1,
          pending: 0,
        },
        { ...exact, mode: "autoplay", client: "android", position: 3 },
      ],
    });
    expect(html).toContain("My radio");
    expect(html).toContain("Autoplay");
    expect(html).toContain("Position in response");
    expect(html).toContain("3+");
    expect(html).toContain("60%");
    expect(html).toContain("10%");
  });

  it("keeps pending recommendations visible without reporting a zero rate", () => {
    const html = render({ ...empty, exactRadio: [exact] });
    expect(html).toContain("Not evaluated yet");
    expect(html).toContain("—");
    expect(html).not.toContain("NaN");
    expect(html).not.toContain("Collecting statistics");
    expect(html).not.toContain("Discoveries");
  });

  it("uses actual starts as the denominator for discoveries across positions", () => {
    const html = render({
      ...empty,
      exactRadio: [
        { ...exact, started: 3, measured: 1, discoveryStarts: 1 },
        { ...exact, position: 2, started: 2, measured: 0, discoveryStarts: 0 },
      ],
    });
    expect(html).toContain("Discoveries");
    expect(html).toContain("20%");
    expect(html).toContain("33%");
  });

  it("keeps the previous policy separate from the latest measurements", () => {
    const html = render({
      ...empty,
      exactRadio: [
        { ...exact, policyVersion: 2, started: 5, discoveryStarts: 0 },
        { ...exact, policyVersion: 3, started: 5, discoveryStarts: 2 },
      ],
    });
    expect(html).toContain("Radio algorithm v2");
    expect(html).toContain("Radio algorithm v3");
    expect(html).toContain("40%");
    expect(html).not.toContain("<td>20%");
  });
});
