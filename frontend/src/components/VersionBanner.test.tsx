// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import { queries } from "@/lib/queries";
import { VersionBanner } from "./VersionBanner";

beforeEach(() => vi.stubEnv("APP_VERSION", "1.2.4"));
afterEach(() => vi.unstubAllEnvs());

function render(config?: { version?: string }) {
  const client = new QueryClient();
  if (config) {
    client.setQueryData(queries.config().queryKey, {
      maxUploadBytes: 0,
      maxImageUploadBytes: 0,
      accessTokenMinutes: 60,
      ...config,
    });
  }
  return renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <QueryClientProvider client={client}>
        <VersionBanner />
      </QueryClientProvider>
    </I18nProvider>,
  );
}

it("shows both installed versions when they differ", () => {
  const markup = render({ version: "1.2.5" });
  expect(markup).toContain('role="status"');
  expect(markup).toContain("Versions don’t match");
  expect(markup).toContain("App 1.2.4, server 1.2.5.");
});

it("reports a connected server that did not return a version", () => {
  const markup = render({});
  expect(markup).toContain("Server version unknown");
  expect(markup).toContain("This app needs server version 1.2.4.");
});

it("stays hidden before the server responds and when versions match", () => {
  expect(render()).toBe("");
  expect(render({ version: "1.2.4" })).toBe("");
});
