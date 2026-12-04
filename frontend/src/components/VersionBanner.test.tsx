// SPDX-License-Identifier: AGPL-3.0-only

import { useQuery } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import { VersionBanner } from "./VersionBanner";

vi.mock("@tanstack/react-query", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@tanstack/react-query")>()),
  useQuery: vi.fn(),
}));

beforeEach(() => vi.stubEnv("APP_VERSION", "1.2.4"));
afterEach(() => vi.unstubAllEnvs());

function render(config?: { version?: string }, { fresh = true, failed = false } = {}) {
  vi.mocked(useQuery, { partial: true }).mockReturnValue({
    data: config,
    isFetchedAfterMount: config !== undefined && fresh,
    isSuccess: config !== undefined && !failed,
    failureCount: failed ? 1 : 0,
  });
  return renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <VersionBanner />
    </I18nProvider>,
  );
}

it("shows both installed versions when they differ", () => {
  const markup = render({ version: "1.2.5" });
  expect(markup).toContain('role="status"');
  expect(markup).toContain("Versions don’t match");
  expect(markup).toContain("App 1.2.4, server 1.2.5.");
  expect(markup).toContain('aria-label="Close"');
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

it("hides a cached warning when the server check fails", () => {
  expect(render({ version: "1.2.5" }, { failed: true })).toBe("");
  expect(render({}, { failed: true })).toBe("");
});

it("waits for a fresh server check after mounting with cached config", () => {
  expect(render({ version: "1.2.5" }, { fresh: false })).toBe("");
});
